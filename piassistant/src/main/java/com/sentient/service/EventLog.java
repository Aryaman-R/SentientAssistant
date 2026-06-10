package com.sentient.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * STRETCH §7: durable append-only event log. Every WS broadcast adds a line
 * here as an audit trail. The read side ({@link #readSince}/{@link #typeHistogram})
 * is the foundation for retrospective "what happened around 4 pm" queries and a
 * future BriefingService anomaly corpus, but is not consumed yet — today the
 * briefing engine renders purely from the profile (see BriefingService).
 *
 * <p>Stored at {@code ~/.sentient_events.ndjson}. Per-master only — does
 * NOT replicate over the mesh (an event stream containing chat turns and
 * presence hints is sensitive; the mesh exclusion contract holds it back).
 *
 * <p>One line per event:
 * <pre>{"ts":1716120000000,"type":"chat_word","data":{"word":"hello"}}</pre>
 *
 * <p>Rotation: when the file crosses 25 MB it gets renamed with a
 * {@code .yyyyMMdd-HHmmss} suffix and a fresh one is started. Old rotated
 * files are kept indefinitely — disk is cheap, history is valuable.
 */
public final class EventLog {

    /** Skip persistence for messages of these types (they're either noise or
     *  already enormous and rotate-heavy on their own). */
    private static final java.util.Set<String> SKIP_TYPES = java.util.Set.of(
            "tts_audio",        // base64 audio data, too big
            "screen_frame",     // base64 screen captures, too big
            "chat_word",        // streaming words; we capture chat_done instead
            "vault_updated",    // already covered by separate audit log
            "autofill_request", // carries a cleartext vault password — must never persist
            "ping",
            "mesh_peers");      // pushed on connect, not user-facing

    /** Field names whose values are secrets and must never reach the durable log. */
    private static final java.util.Set<String> SENSITIVE_KEYS = java.util.Set.of(
            "password", "secret", "token", "apiKey", "api_key",
            "accessToken", "refreshToken", "authToken");

    private static final Path DEFAULT_FILE = Paths.get(
            System.getProperty("user.home"), ".sentient_events.ndjson");
    private static final long ROTATE_BYTES = 25L * 1024 * 1024;
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final Path file;
    private final Object lock = new Object();

    public EventLog() { this(DEFAULT_FILE); }
    public EventLog(Path file) { this.file = file; }

    public Path file() { return file; }

    /** Append one event with the given {@code type} and arbitrary JSON payload. */
    public void log(String type, JsonObject data) {
        if (type == null || type.isEmpty() || SKIP_TYPES.contains(type)) return;
        JsonObject row = new JsonObject();
        row.addProperty("ts", System.currentTimeMillis());
        row.addProperty("type", type);
        if (data != null) row.add("data", redactSecrets(data));
        synchronized (lock) {
            try {
                Path parent = file.getParent();
                if (parent != null) Files.createDirectories(parent);
                if (Files.exists(file) && Files.size(file) > ROTATE_BYTES) {
                    // Second-precision stamp can collide if two rotations land in the
                    // same wall-clock second — add a nano suffix so the move never
                    // throws FileAlreadyExistsException and stalls rotation.
                    Path rotated = file.resolveSibling(
                            file.getFileName().toString() + "."
                                    + LocalDateTime.now().format(STAMP)
                                    + "-" + (System.nanoTime() % 100_000));
                    Files.move(file, rotated);
                }
                Files.writeString(file, row.toString() + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ioe) {
                System.err.println("[EventLog] write failed: " + ioe.getMessage());
            }
        }
    }

    /**
     * Belt-and-suspenders: even if a future message type slips past
     * {@link #SKIP_TYPES}, never let a secret-bearing field reach the durable
     * log. Returns {@code data} untouched when it carries no sensitive keys.
     */
    private static JsonObject redactSecrets(JsonObject data) {
        boolean needs = false;
        for (String k : data.keySet()) {
            if (SENSITIVE_KEYS.contains(k)) { needs = true; break; }
        }
        if (!needs) return data;
        JsonObject copy = new JsonObject();
        for (java.util.Map.Entry<String, com.google.gson.JsonElement> e : data.entrySet()) {
            copy.add(e.getKey(), SENSITIVE_KEYS.contains(e.getKey())
                    ? new com.google.gson.JsonPrimitive("***redacted***")
                    : e.getValue());
        }
        return copy;
    }

    /**
     * Read events newer than {@code sinceMs} (epoch). Returns them in
     * insertion order. Best-effort: lines that won't parse are skipped.
     */
    public List<JsonObject> readSince(long sinceMs) {
        List<JsonObject> out = new ArrayList<>();
        if (!Files.exists(file)) return out;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    JsonObject o = JsonParser.parseString(line).getAsJsonObject();
                    long ts = o.has("ts") ? o.get("ts").getAsLong() : 0L;
                    if (ts >= sinceMs) out.add(o);
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            System.err.println("[EventLog] read failed: " + e.getMessage());
        }
        return out;
    }

    /**
     * Rotation-aware variant of {@link #readSince}: also scans rotated
     * siblings ({@code <fileName>.yyyyMMdd-HHmmss-<n>}, see the rename in
     * {@link #log}) so a window that crosses the 25 MB rotation boundary
     * doesn't silently truncate. Rotated files whose lastModified is older
     * than {@code sinceMs} are pruned without being read (a rotated file's
     * mtime is its newest row, so nothing inside can match). Rows are parsed
     * exactly like {@link #readSince} (unparseable lines skipped), filtered
     * to {@code ts >= sinceMs} and returned sorted by ts ascending.
     */
    public List<JsonObject> readSinceAll(long sinceMs) {
        List<Path> sources = new ArrayList<>();
        Path parent = file.getParent();
        String prefix = file.getFileName().toString() + ".";
        if (parent != null && Files.isDirectory(parent)) {
            try (java.util.stream.Stream<Path> siblings = Files.list(parent)) {
                siblings.filter(p -> p.getFileName().toString().startsWith(prefix))
                        .filter(p -> {
                            try { return Files.getLastModifiedTime(p).toMillis() >= sinceMs; }
                            catch (IOException e) { return true; } // can't tell — read it
                        })
                        .forEach(sources::add);
            } catch (IOException e) {
                System.err.println("[EventLog] sibling scan failed: " + e.getMessage());
            }
        }
        sources.add(file); // active file last; sort below fixes ordering anyway
        List<JsonObject> out = new ArrayList<>();
        for (Path src : sources) {
            if (!Files.exists(src)) continue;
            try {
                for (String line : Files.readAllLines(src, StandardCharsets.UTF_8)) {
                    if (line.isBlank()) continue;
                    try {
                        JsonObject o = JsonParser.parseString(line).getAsJsonObject();
                        long ts = o.has("ts") ? o.get("ts").getAsLong() : 0L;
                        if (ts >= sinceMs) out.add(o);
                    } catch (Exception ignored) {}
                }
            } catch (IOException e) {
                System.err.println("[EventLog] read failed: " + e.getMessage());
            }
        }
        out.sort(java.util.Comparator.comparingLong(
                o -> o.has("ts") ? o.get("ts").getAsLong() : 0L));
        return out;
    }

    /**
     * Naive frequency table: count of each event type within the last
     * {@code windowMs}. Used by anomaly hints and the briefing engine to
     * detect "X didn't happen today even though it usually does."
     */
    public Map<String, Long> typeHistogram(long windowMs) {
        long since = System.currentTimeMillis() - windowMs;
        Map<String, Long> hist = new LinkedHashMap<>();
        for (JsonObject e : readSince(since)) {
            String t = e.has("type") ? e.get("type").getAsString() : "?";
            hist.merge(t, 1L, Long::sum);
        }
        return hist;
    }

    /** Test seam — wipes the log file. */
    public void wipe() {
        synchronized (lock) {
            try { Files.deleteIfExists(file); } catch (IOException ignored) {}
        }
    }
}
