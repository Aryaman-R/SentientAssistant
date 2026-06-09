package com.sentient.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sentient.agent.AgentLlm;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Knowledge-graph layer on top of {@link MemoryService} (STRETCH §6, second
 * half). Where episodic memory stores raw conversation turns, this distils
 * durable, structured facts as {@code (subject, predicate, object)} triples —
 * "user | is trying to cut down | coffee", "user's sister | is getting married |
 * in June". Those facts are deduplicated, persisted, and injected into the chat
 * system prompt as a {@code ## Known facts} block so the assistant grounds
 * "my tasks" / "my sister" correctly across sessions.
 *
 * <p>Mirrors the {@link MemoryService} design on purpose: an append-only NDJSON
 * file at {@code ~/.sentient_kg.ndjson}, an in-memory mirror for cheap reads, a
 * {@link #current()} handle, no new heavy dependency. Extraction is an LLM pass
 * (kept separate from parsing so the parser is unit-testable); it is triggered
 * explicitly (a button / REST call), never per chat turn, so it adds no
 * surprise latency or cost.
 *
 * <p>Thread-safety: the mirror is a {@link ConcurrentHashMap} keyed by triple
 * id; file mutations serialise on {@link #writeLock}.
 */
public class KnowledgeGraphService {

    public static final Path DEFAULT_PATH = Paths.get(
            System.getProperty("user.home"), ".sentient_kg.ndjson");

    /** A single knowledge-graph edge. */
    public static class Triple {
        public String id;          // sha-1 of the normalised subject|predicate|object (dedup key)
        public String subject;
        public String predicate;
        public String object;
        public String source;      // provenance: "memory:auto", "manual", "chat"
        public long createdAt;
        public long updatedAt;      // bumped when the same fact is re-asserted
        public int hits = 1;        // times asserted — a cheap confidence proxy
    }

    private final Path path;
    private final Gson gson = new GsonBuilder().serializeNulls().create();
    /** id → triple. */
    private final Map<String, Triple> mirror = new ConcurrentHashMap<>();
    private final Object writeLock = new Object();

    public KnowledgeGraphService() { this(DEFAULT_PATH); }

    public KnowledgeGraphService(Path path) {
        this.path = path;
        load();
    }

    // ── Loading + persistence ──────────────────────────

    private void load() {
        try {
            if (!Files.exists(path)) { Files.createFile(path); return; }
            // Later lines win, so a re-asserted (and rewritten) triple collapses
            // to one entry even if a crash left duplicate ids in the file.
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    Triple t = gson.fromJson(line, Triple.class);
                    if (t != null && t.id != null && t.subject != null
                            && t.predicate != null && t.object != null) {
                        mirror.put(t.id, t);
                    }
                } catch (Exception ignored) { /* skip a corrupt line */ }
            }
        } catch (IOException e) {
            System.err.println("[KG] Could not load store: " + e.getMessage());
        }
    }

    private void appendLine(Triple t) throws IOException {
        synchronized (writeLock) {
            try (BufferedWriter w = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                w.write(gson.toJson(t));
                w.newLine();
            }
        }
    }

    /** Rewrite the whole file from the mirror. Used after a bump / delete / purge. */
    private void rewriteFile() throws IOException {
        synchronized (writeLock) {
            List<String> lines = new ArrayList<>();
            for (Triple t : mirror.values()) lines.add(gson.toJson(t));
            com.sentient.util.AtomicWrite.writeLines(path, lines);
        }
    }

    // ── Public API ─────────────────────────────────────

    /**
     * Add a fact. Re-asserting an existing triple (same normalised s/p/o) doesn't
     * duplicate it — it bumps {@code hits} + {@code updatedAt} and returns the
     * existing record. Returns null if any component is blank.
     */
    public Triple add(String subject, String predicate, String object, String source) {
        String s = clean(subject), p = clean(predicate), o = clean(object);
        if (s.isEmpty() || p.isEmpty() || o.isEmpty()) return null;
        String id = idFor(s, p, o);
        Triple existing = mirror.get(id);
        if (existing != null) {
            existing.hits++;
            existing.updatedAt = System.currentTimeMillis();
            // Keep the original provenance: a re-derivation from memory must not
            // silently downgrade a hand-entered "manual" fact to "memory:auto".
            if ((existing.source == null || existing.source.isBlank())
                    && source != null && !source.isBlank()) existing.source = source;
            try { rewriteFile(); } catch (IOException e) {
                System.err.println("[KG] Rewrite after re-assert failed: " + e.getMessage());
            }
            return existing;
        }
        Triple t = new Triple();
        t.id = id;
        t.subject = s; t.predicate = p; t.object = o;
        t.source = source == null ? "" : source;
        t.createdAt = System.currentTimeMillis();
        t.updatedAt = t.createdAt;
        t.hits = 1;
        mirror.put(id, t);
        try { appendLine(t); } catch (IOException e) {
            System.err.println("[KG] Append failed: " + e.getMessage());
        }
        return t;
    }

    /**
     * Extract durable facts from free text via the LLM and add them. Parsing is
     * delegated to {@link #parseTriples} so it can be tested without a model.
     * Returns the number of <i>new</i> triples added (re-asserted ones don't
     * count). Propagates the LLM's exception so the caller can report "no engine
     * reachable" rather than silently doing nothing.
     */
    public int extractInto(String text, String source, AgentLlm llm) throws Exception {
        if (text == null || text.isBlank() || llm == null) return 0;
        String raw = llm.complete(EXTRACT_SYSTEM, "TEXT:\n" + text);
        int before = mirror.size();
        for (String[] spo : parseTriples(raw)) {
            add(spo[0], spo[1], spo[2], source);
        }
        return mirror.size() - before;
    }

    /** All triples, most-recently-touched first. */
    public List<Triple> all() {
        List<Triple> out = new ArrayList<>(mirror.values());
        out.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        return out;
    }

    /** Triples mentioning the entity (case-insensitive substring on subject or object). */
    public List<Triple> forEntity(String entity) {
        List<Triple> out = new ArrayList<>();
        if (entity == null || entity.isBlank()) return out;
        String needle = entity.trim().toLowerCase();
        for (Triple t : mirror.values()) {
            if (t.subject.toLowerCase().contains(needle) || t.object.toLowerCase().contains(needle)) {
                out.add(t);
            }
        }
        out.sort((a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        return out;
    }

    /** Up to k triples most relevant to the query (token overlap over s/p/o). */
    public List<Triple> query(String queryText, int k) {
        Set<String> qTokens = new HashSet<>(MemoryService.tokenize(queryText));
        if (qTokens.isEmpty()) return List.of();
        List<double[]> scored = new ArrayList<>(); // [snapshotIndex, score]
        List<Triple> snapshot = new ArrayList<>(mirror.values());
        for (int i = 0; i < snapshot.size(); i++) {
            double s = relevance(snapshot.get(i), qTokens);
            if (s > 0) scored.add(new double[]{i, s});
        }
        scored.sort((a, b) -> Double.compare(b[1], a[1]));
        List<Triple> out = new ArrayList<>();
        for (int i = 0; i < Math.min(k, scored.size()); i++) out.add(snapshot.get((int) scored.get(i)[0]));
        return out;
    }

    private static double relevance(Triple t, Set<String> qTokens) {
        Set<String> toks = new HashSet<>(MemoryService.tokenize(
                t.subject + " " + t.predicate + " " + t.object));
        int overlap = 0;
        for (String q : qTokens) if (toks.contains(q)) overlap++;
        if (overlap == 0) return 0.0;
        // Slight nudge for facts asserted more than once — they're more reliable.
        return overlap + 0.15 * Math.log(1.0 + Math.max(0, t.hits - 1));
    }

    /**
     * Build a "## Known facts" block for the system prompt, relevant to the query.
     * Empty string when nothing matches, so the caller can append unconditionally.
     */
    public String buildPromptBlock(String queryText, int k) {
        List<Triple> hits = query(queryText, k);
        if (hits.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("## Known facts about this user\n");
        sb.append("(Structured facts learned over time. Use them naturally; never recite verbatim.)\n");
        for (Triple t : hits) {
            sb.append("- ").append(t.subject).append(" ")
              .append(t.predicate).append(" ").append(t.object).append("\n");
        }
        return sb.toString();
    }

    public boolean removeById(String id) {
        if (id == null || mirror.remove(id) == null) return false;
        try { rewriteFile(); } catch (IOException e) {
            System.err.println("[KG] Rewrite after delete failed: " + e.getMessage());
        }
        return true;
    }

    /**
     * Drop every triple mentioning the topic (case-insensitive substring on the
     * subject or object). Returns the count. The predicate — a generic verb
     * phrase like "likes" / "owns" — is intentionally excluded so "forget about
     * X" can't nuke unrelated facts that merely share a relationship word; this
     * matches {@link MemoryService#forgetByTopic} (content, not structure).
     */
    public int removeByTopic(String topic) {
        if (topic == null || topic.isBlank()) return 0;
        String needle = topic.trim().toLowerCase();
        List<String> doomed = new ArrayList<>();
        for (Triple t : mirror.values()) {
            if (t.subject.toLowerCase().contains(needle)
                    || t.object.toLowerCase().contains(needle)) doomed.add(t.id);
        }
        if (doomed.isEmpty()) return 0;
        for (String id : doomed) mirror.remove(id);
        try { rewriteFile(); } catch (IOException e) {
            System.err.println("[KG] Rewrite after forget-topic failed: " + e.getMessage());
        }
        return doomed.size();
    }

    public void purgeAll() {
        mirror.clear();
        try { rewriteFile(); } catch (IOException e) {
            System.err.println("[KG] Purge rewrite failed: " + e.getMessage());
        }
    }

    public int size() { return mirror.size(); }

    public JsonObject toJson(Triple t) {
        return JsonParser.parseString(gson.toJson(t)).getAsJsonObject();
    }

    // ── Extraction prompt + parsing ────────────────────

    static final String EXTRACT_SYSTEM = """
            You extract durable facts about the user and their world from text, as knowledge-graph triples.

            Output ONLY triples, one per line, in exactly this form:
            subject | predicate | object

            Rules:
            - Capture stable, useful facts: preferences, relationships, goals, possessions, plans, recurring habits, important dates.
            - Skip small talk, transient state ("is tired right now"), questions, and anything you are not confident is actually true.
            - Use "user" as the subject for facts about the person being assisted (e.g. user | is trying to cut down | coffee).
            - Keep subject and object short noun phrases; keep predicate a short verb phrase.
            - One fact per line. No numbering, no bullets, no commentary, no blank lines.
            - If there are no durable facts, output nothing at all.
            """;

    /**
     * Parse the LLM's triple list. Tolerant of leading bullets / numbering and
     * of extra pipe-separated fields (everything past the predicate folds into
     * the object). Lines without at least three pipe-separated parts are skipped.
     */
    static List<String[]> parseTriples(String raw) {
        List<String[]> out = new ArrayList<>();
        if (raw == null) return out;
        for (String line : raw.split("\\R")) {
            // strip a leading bullet / number marker ("- ", "* ", "1. ", "2) ")
            String s = line.strip().replaceFirst("^\\s*(?:[-*•]|\\d+[.)])\\s*", "");
            if (s.isEmpty() || !s.contains("|")) continue;
            String[] parts = s.split("\\|");
            if (parts.length < 3) continue;
            String subject = parts[0].strip();
            String predicate = parts[1].strip();
            StringBuilder obj = new StringBuilder(parts[2].strip());
            for (int i = 3; i < parts.length; i++) obj.append(" | ").append(parts[i].strip());
            String object = obj.toString().strip();
            if (subject.isEmpty() || predicate.isEmpty() || object.isEmpty()) continue;
            out.add(new String[]{subject, predicate, object});
        }
        return out;
    }

    // ── Helpers ────────────────────────────────────────

    private static String clean(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ");
    }

    /**
     * Dedup key: SHA-1 of the case-insensitive, whitespace-normalised
     * subject/predicate/object joined by U+001F (the ASCII unit separator). The
     * delimiter — which cannot appear in a cleaned field — keeps field
     * boundaries unambiguous, so ("a","b","cd") and ("a","bc","d") never collide.
     */
    private static String idFor(String s, String p, String o) {
        String key = (s + "\u001f" + p + "\u001f" + o).toLowerCase();
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] h = md.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(40);
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return UUID.randomUUID().toString();
        }
    }
}
