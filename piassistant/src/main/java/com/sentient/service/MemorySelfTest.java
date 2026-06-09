package com.sentient.service;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Offline, deterministic self-test for {@link MemoryService} — the most complex
 * component in the memory subsystem (BM25 scoring, IDF, recency/role weighting,
 * delete/rewrite, corrupt-line tolerance) and previously the only sibling service
 * with no test at all. Run after any change:
 * {@code java -cp ... com.sentient.service.MemorySelfTest}
 */
public final class MemorySelfTest {

    public static void main(String[] args) {
        try {
            testRelevanceRetrieval();
            testNoOverlapReturnsEmpty();
            testFactOutranksChat();
            testCorruptLineToleranceOnLoad();
            testForgetAndPersistence();
            testPurge();
            System.out.println("[MemorySelfTest] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[MemorySelfTest] FAILED: " + ae.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("[MemorySelfTest] ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(2);
        }
    }

    private static void testRelevanceRetrieval() throws Exception {
        Path p = tmp();
        try {
            MemoryService m = new MemoryService(p);
            m.remember("chat", "user", "I am researching the best heat pump for my house", "");
            m.remember("chat", "user", "my favourite pasta recipe uses fresh basil", "");
            List<MemoryService.Entry> hits = m.recall("which heat pump did I look at", 3);
            require(!hits.isEmpty(), "a relevant memory is returned");
            require(hits.get(0).content.contains("heat pump"),
                    "top hit is the heat-pump entry, got: " + hits.get(0).content);
            // The pasta entry shares no query tokens, so it must not appear.
            require(hits.stream().noneMatch(e -> e.content.contains("pasta")),
                    "unrelated pasta entry not surfaced");
            String block = m.buildPromptBlock("heat pump", 3);
            require(block.contains("Relevant memories") && block.contains("heat pump"),
                    "prompt block carries the relevant memory");
        } finally { cleanup(p); }
    }

    private static void testNoOverlapReturnsEmpty() throws Exception {
        Path p = tmp();
        try {
            MemoryService m = new MemoryService(p);
            m.remember("chat", "user", "the weather was sunny on Tuesday", "");
            require(m.recall("quantum chromodynamics lagrangian", 5).isEmpty(),
                    "no-overlap query returns no hits");
            require(m.buildPromptBlock("quantum chromodynamics", 5).isEmpty(),
                    "no-overlap prompt block is empty (no-op injection)");
        } finally { cleanup(p); }
    }

    private static void testFactOutranksChat() throws Exception {
        Path p = tmp();
        try {
            MemoryService m = new MemoryService(p);
            // Identical content + near-identical recency: the only differentiator is the
            // 1.4x "fact" namespace boost, so the fact must rank first deterministically.
            m.remember("fact", "fact", "quitting coffee this month", "");
            m.remember("chat", "assistant", "quitting coffee this month", "");
            List<MemoryService.Entry> hits = m.recall("coffee", 2);
            require(hits.size() == 2, "both entries match the query");
            require("fact".equals(hits.get(0).namespace),
                    "fact-namespace entry outranks the chat entry, got: " + hits.get(0).namespace);
        } finally { cleanup(p); }
    }

    private static void testCorruptLineToleranceOnLoad() throws Exception {
        Path p = tmp();
        try {
            // Hand-author an NDJSON file: one valid entry, a blank line, and garbage.
            String valid = "{\"id\":\"x1\",\"ts\":1000,\"namespace\":\"chat\",\"role\":\"user\","
                    + "\"source\":\"\",\"content\":\"solar panels on the roof\",\"tags\":[]}";
            Files.write(p, List.of(valid, "", "{ this is not valid json", "   "), StandardCharsets.UTF_8);

            MemoryService m = new MemoryService(p);
            require(m.size() == 1, "only the one valid line loaded, got " + m.size());
            require(!m.recall("solar panels", 3).isEmpty(), "the surviving entry is retrievable");
        } finally { cleanup(p); }
    }

    private static void testForgetAndPersistence() throws Exception {
        Path p = tmp();
        try {
            MemoryService m = new MemoryService(p);
            m.remember("chat", "user", "book a dentist appointment", "");
            m.remember("chat", "user", "the dentist is on Main Street", "");
            m.remember("chat", "user", "renew the car insurance", "");
            require(m.size() == 3, "three entries stored");

            int removed = m.forgetByTopic("dentist");
            require(removed == 2, "forgetByTopic removed both dentist entries, got " + removed);
            require(m.size() == 1, "one entry remains in the mirror");

            // Reload from disk: the atomic rewrite must have persisted the deletion.
            MemoryService reloaded = new MemoryService(p);
            require(reloaded.size() == 1, "deletion persisted to disk, reloaded size " + reloaded.size());
            require(reloaded.recall("dentist", 5).isEmpty(), "forgotten topic gone after reload");

            // forgetById on the survivor.
            String id = reloaded.all().get(0).id;
            require(reloaded.forgetById(id), "forgetById removes the survivor");
            require(reloaded.size() == 0, "mirror now empty");
        } finally { cleanup(p); }
    }

    private static void testPurge() throws Exception {
        Path p = tmp();
        try {
            MemoryService m = new MemoryService(p);
            m.remember("chat", "user", "one", "");
            m.remember("chat", "user", "two", "");
            m.purgeAll();
            require(m.size() == 0, "purge empties the mirror");
            require(new MemoryService(p).size() == 0, "purge persisted to disk");
        } finally { cleanup(p); }
    }

    // ── helpers ──────────────────────────────────────────

    private static Path tmp() throws Exception {
        return Files.createTempFile("mem-selftest-", ".ndjson");
    }

    private static void cleanup(Path p) {
        try { Files.deleteIfExists(p); } catch (Exception ignored) {}
        try { Files.deleteIfExists(p.resolveSibling(p.getFileName() + ".tmp")); } catch (Exception ignored) {}
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}
