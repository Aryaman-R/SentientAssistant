package com.sentient.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * STRETCH §14: Conversation git. Every user / assistant turn is a node in a
 * Merkle DAG; the file at {@code ~/.sentient_chat_graph.ndjson} is the
 * append-only durable form.
 *
 * <p>A node carries:
 * <ul>
 *   <li>{@code id} — Base64 of the SHA-256 of {role, content, parents, ts},
 *       so two identical replies under identical parents collapse into the
 *       same node (content-addressed).</li>
 *   <li>{@code parents} — list of parent ids; for a linear conversation this
 *       is always a single-element list pointing at the previous turn.</li>
 *   <li>{@code role} — {@code "user"} or {@code "assistant"} or
 *       {@code "system"}.</li>
 *   <li>{@code content} — the message body. Stored verbatim.</li>
 *   <li>{@code model} — for assistant nodes, the engine/model that produced
 *       the reply ({@code "groq:llama-3.3-70b"}, {@code "local:qwen-7b"},
 *       etc.).</li>
 *   <li>{@code tools_used} — JSON array of any [CMD:…] tags extracted from
 *       the model's raw response.</li>
 *   <li>{@code ts} — UTC milliseconds.</li>
 *   <li>{@code session} — session id (the per-tab session id from the WS
 *       {@code init} message). Groups nodes into logical conversations.</li>
 *   <li>{@code attachments} — names of any uploaded files for this turn.</li>
 * </ul>
 *
 * <p>The head per session is held in-memory; it survives a restart by
 * walking the log and picking the latest node per session. Branching is
 * cheap — just point the head at any prior node and the next mutation
 * creates a sibling.
 *
 * <p>Per the MESH_PLAN.md exclusion rules, the chat graph is per-master and
 * NEVER replicates over the mesh. The store sits outside the
 * {@code ReplicatedDoc} apparatus on purpose.
 */
public final class ChatGraphStore {

    private static final Path DEFAULT_FILE = Paths.get(
            System.getProperty("user.home"), ".sentient_chat_graph.ndjson");

    private final Path file;
    /** All known nodes by id, populated on load + on every {@link #append}. */
    private final Map<String, JsonObject> nodes = new ConcurrentHashMap<>();
    /** sessionId → current head node id. */
    private final Map<String, String> headBySession = new ConcurrentHashMap<>();
    /** Single-instance writer guard. */
    private final Object writeLock = new Object();

    public ChatGraphStore() { this(DEFAULT_FILE); }
    public ChatGraphStore(Path file) {
        this.file = file;
        load();
    }

    public Path file() { return file; }

    /** All nodes, in insertion order. */
    public List<JsonObject> all() {
        List<JsonObject> out = new ArrayList<>(nodes.values());
        out.sort((a, b) -> Long.compare(longOr(a, "ts", 0), longOr(b, "ts", 0)));
        return out;
    }

    /** Look up a single node by id. */
    public JsonObject get(String id) {
        if (id == null || id.isEmpty()) return null;
        JsonObject src = nodes.get(id);
        if (src == null) return null;
        // Defensive copy so callers can't mutate the cache.
        return JsonParser.parseString(src.toString()).getAsJsonObject();
    }

    /** Current head for a session (null if no turns recorded yet). */
    public String headFor(String sessionId) {
        return sessionId == null ? null : headBySession.get(sessionId);
    }

    /** Move the head pointer to {@code nodeId}. Used by the "branch from here" + "rewind" flows. */
    public boolean setHead(String sessionId, String nodeId) {
        if (sessionId == null || nodeId == null) return false;
        if (!nodes.containsKey(nodeId)) return false;
        headBySession.put(sessionId, nodeId);
        return true;
    }

    /**
     * Append a node. The current head for {@code sessionId} becomes the
     * default parent unless {@code parentOverride} is non-null. The newly
     * appended node becomes the head.
     *
     * @return the newly-created node id (content-addressed).
     */
    public String append(String sessionId, String role, String content, String model,
                         List<String> tools, List<String> attachments, String parentOverride) {
        long ts = System.currentTimeMillis();
        String parent = parentOverride != null ? parentOverride : headFor(sessionId);
        List<String> parents = parent == null ? Collections.emptyList() : Collections.singletonList(parent);

        JsonObject node = new JsonObject();
        node.addProperty("role", role == null ? "user" : role);
        node.addProperty("content", content == null ? "" : content);
        if (model != null && !model.isEmpty()) node.addProperty("model", model);
        node.addProperty("ts", ts);
        if (sessionId != null) node.addProperty("session", sessionId);
        JsonArray parentArr = new JsonArray();
        for (String p : parents) parentArr.add(p);
        node.add("parents", parentArr);
        if (tools != null && !tools.isEmpty()) {
            JsonArray ta = new JsonArray();
            for (String t : tools) ta.add(t);
            node.add("tools_used", ta);
        }
        if (attachments != null && !attachments.isEmpty()) {
            JsonArray aa = new JsonArray();
            for (String a : attachments) aa.add(a);
            node.add("attachments", aa);
        }

        // Content-addressed id over a stable representation.
        String id = sha256Id(role, content, parents, ts);
        node.addProperty("id", id);

        synchronized (writeLock) {
            // De-dup: if we already have this id, reuse the existing entry +
            // bump the head pointer. (Content-addressed: same content + same
            // parents + same ts second-of-day → same id, which is rare but
            // possible.)
            JsonObject existing = nodes.get(id);
            if (existing == null) {
                nodes.put(id, node);
                try { appendLine(node); }
                catch (IOException ioe) {
                    System.err.println("[ChatGraphStore] append failed: " + ioe.getMessage());
                }
            }
            if (sessionId != null) headBySession.put(sessionId, id);
        }
        return id;
    }

    /**
     * Reconstruct the linear chat history from the root to {@code headId} by
     * walking the {@code parents[0]} chain. Returns a list ordered root → leaf.
     */
    public List<JsonObject> pathToHead(String headId) {
        List<JsonObject> chain = new ArrayList<>();
        String cur = headId;
        int safety = 10_000;
        while (cur != null && safety-- > 0) {
            JsonObject n = nodes.get(cur);
            if (n == null) break;
            chain.add(n);
            JsonArray ps = n.has("parents") && n.get("parents").isJsonArray()
                    ? n.getAsJsonArray("parents")
                    : null;
            cur = (ps != null && ps.size() > 0) ? ps.get(0).getAsString() : null;
        }
        Collections.reverse(chain);
        return chain;
    }

    /** Diagnostics snapshot for the {@code /api/chat/graph/info} endpoint. */
    public Map<String, Object> diagnostics() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("nodeCount", nodes.size());
        out.put("sessionCount", headBySession.size());
        out.put("file", file.toString());
        return out;
    }

    // ── Persistence ─────────────────────────────────────

    private void load() {
        if (!Files.exists(file)) return;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    JsonObject node = JsonParser.parseString(line).getAsJsonObject();
                    String id = node.has("id") ? node.get("id").getAsString() : null;
                    if (id != null) nodes.put(id, node);
                    // Pick the latest node per session as that session's head.
                    if (node.has("session")) {
                        String sid = node.get("session").getAsString();
                        String existingHead = headBySession.get(sid);
                        if (existingHead == null
                                || longOr(node, "ts", 0) >= longOr(nodes.get(existingHead), "ts", 0)) {
                            headBySession.put(sid, id);
                        }
                    }
                } catch (Exception e) {
                    System.err.println("[ChatGraphStore] skipping bad line: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            System.err.println("[ChatGraphStore] load failed: " + e.getMessage());
        }
    }

    private void appendLine(JsonObject node) throws IOException {
        Path parent = file.getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.writeString(file, node.toString() + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static long longOr(JsonObject o, String key, long def) {
        if (o == null || !o.has(key) || o.get(key).isJsonNull()) return def;
        try { return o.get(key).getAsLong(); }
        catch (Exception e) { return def; }
    }

    private static String sha256Id(String role, String content, List<String> parents, long ts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((role == null ? "" : role).getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update((content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            for (String p : parents) {
                md.update(p.getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0);
            }
            md.update(Long.toString(ts).getBytes(StandardCharsets.UTF_8));
            byte[] out = md.digest();
            // 16 bytes is plenty for our scale, base64-url so it's URL-safe.
            return Base64.getUrlEncoder().withoutPadding().encodeToString(java.util.Arrays.copyOf(out, 16));
        } catch (NoSuchAlgorithmException e) {
            // Shouldn't happen: SHA-256 is always available in JRE.
            return UUID.randomUUID().toString();
        }
    }

    /** Test seam — drop everything (in-memory + on-disk). */
    public void wipe() {
        synchronized (writeLock) {
            nodes.clear();
            headBySession.clear();
            try { Files.deleteIfExists(file); } catch (IOException ignored) {}
        }
    }
}
