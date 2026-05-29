package com.sentient.service;

import com.sentient.agent.AgentLlm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Offline smoke tests for {@link KnowledgeGraphService}. Run as
 * {@code java -cp <classpath> com.sentient.service.KnowledgeGraphSelfTest}.
 * Mirrors {@code FlashcardSelfTest} / {@code AgentSelfTest}: no JUnit, every
 * check goes through {@link #require}, the exit code reflects pass/fail, and a
 * deterministic {@link AgentLlm} stub stands in for a live model so extraction
 * is verified without a network or API key.
 */
public final class KnowledgeGraphSelfTest {

    private KnowledgeGraphSelfTest() {}

    public static void main(String[] args) {
        try {
            testParseTriples();
            testAddAndDedup();
            testForEntity();
            testQueryAndPromptBlock();
            testQueryRanksByHits();
            testRemoveAndPurge();
            testPersistenceReload();
            testExtractInto();
            System.out.println("[KnowledgeGraphSelfTest] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[KnowledgeGraphSelfTest] FAILED: " + ae.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("[KnowledgeGraphSelfTest] ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(2);
        }
    }

    // ── Parsing (pure) ─────────────────────────────────

    private static void testParseTriples() {
        List<String[]> a = KnowledgeGraphService.parseTriples(
                "user | likes | espresso\n"
              + "- user | is learning | Rust\n"          // bulleted
              + "2. user's sister | is getting married | in June\n"  // numbered
              + "this line has no pipe and is skipped\n"
              + "too | few\n"                            // < 3 parts → skipped
              + "user | uses | a | b | c\n");            // extra pipes fold into object
        require(a.size() == 4, "four valid triples parsed, was " + a.size());
        require(a.get(0)[0].equals("user") && a.get(0)[1].equals("likes") && a.get(0)[2].equals("espresso"),
                "first triple parsed cleanly");
        require(a.get(1)[0].equals("user") && a.get(1)[2].equals("Rust"), "bullet marker stripped");
        require(a.get(2)[0].equals("user's sister"), "numbered marker stripped, multi-word subject kept");
        require(a.get(3)[2].equals("a | b | c"), "extra pipe-separated fields fold into the object");

        require(KnowledgeGraphService.parseTriples(null).isEmpty(), "null input → no triples");
        require(KnowledgeGraphService.parseTriples("  |  |  ").isEmpty(), "all-blank parts → skipped");
    }

    // ── Add + dedup ────────────────────────────────────

    private static void testAddAndDedup() throws Exception {
        Path tmp = freshFile();
        try {
            KnowledgeGraphService kg = new KnowledgeGraphService(tmp);
            KnowledgeGraphService.Triple t1 = kg.add("user", "likes", "Coffee", "manual");
            require(t1 != null && t1.hits == 1, "first add returns a triple with hits=1");
            require(kg.size() == 1, "one triple stored");

            // Same fact, different casing + spacing → same dedup key.
            KnowledgeGraphService.Triple t2 = kg.add("User", "  likes ", "coffee", "auto");
            require(kg.size() == 1, "re-asserting the same fact does not duplicate it");
            require(t2.id.equals(t1.id), "dedup id is case/space insensitive");
            require(t2.hits == 2, "re-assert bumps hits, was " + t2.hits);
            require(t2.subject.equals("user"), "original casing of the stored subject is kept");

            // The field separator keeps boundaries unambiguous: these two distinct
            // facts concatenate to the same "abcd" but must NOT collapse to one id.
            kg.add("a", "b", "cd", "manual");
            kg.add("a", "bc", "d", "manual");
            require(kg.size() == 3, "boundary-ambiguous triples stay distinct (separator works), size=" + kg.size());

            require(kg.add("", "likes", "tea", "manual") == null, "blank subject rejected");
            require(kg.add("user", "likes", "", "manual") == null, "blank object rejected");
            require(kg.size() == 3, "rejected adds don't change the store");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // ── forEntity ──────────────────────────────────────

    private static void testForEntity() throws Exception {
        Path tmp = freshFile();
        try {
            KnowledgeGraphService kg = new KnowledgeGraphService(tmp);
            kg.add("user", "owns", "a Tesla Model 3", "manual");
            kg.add("user's sister", "lives in", "Berlin", "manual");
            kg.add("the cat", "is named", "Tesla", "manual");   // matches via object
            List<KnowledgeGraphService.Triple> tesla = kg.forEntity("tesla");
            require(tesla.size() == 2, "forEntity matches subject AND object substrings, was " + tesla.size());
            require(kg.forEntity("sister").size() == 1, "forEntity matches a subject substring");
            require(kg.forEntity("nonexistent").isEmpty(), "forEntity returns empty for an unknown entity");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // ── query + prompt block ───────────────────────────

    private static void testQueryAndPromptBlock() throws Exception {
        Path tmp = freshFile();
        try {
            KnowledgeGraphService kg = new KnowledgeGraphService(tmp);
            kg.add("user", "is trying to cut down", "coffee", "manual");
            kg.add("user", "is learning", "the guitar", "manual");

            List<KnowledgeGraphService.Triple> hits = kg.query("how much coffee should I drink", 5);
            require(hits.size() == 1, "query returns only token-overlapping triples, was " + hits.size());
            require(hits.get(0).object.equals("coffee"), "the coffee fact is the match");
            require(kg.query("unrelated quantum topic", 5).isEmpty(), "no overlap → no hits");

            String block = kg.buildPromptBlock("tell me about coffee", 5);
            require(block.contains("## Known facts"), "prompt block has the heading");
            require(block.contains("user is trying to cut down coffee"), "prompt block renders the relevant fact");
            require(!block.contains("guitar"), "prompt block excludes irrelevant facts");
            require(kg.buildPromptBlock("nothing relevant here", 5).isEmpty(), "no match → empty block");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // ── query ranking: more-asserted facts win ties ───

    private static void testQueryRanksByHits() throws Exception {
        Path tmp = freshFile();
        try {
            KnowledgeGraphService kg = new KnowledgeGraphService(tmp);
            // Both overlap the query token "coffee" equally; the tie is broken by hits.
            kg.add("user", "buys", "coffee beans", "manual");
            kg.add("user", "brews", "coffee daily", "manual");
            kg.add("user", "brews", "coffee daily", "auto"); // re-assert → hits=2

            List<KnowledgeGraphService.Triple> hits = kg.query("coffee", 5);
            require(hits.size() == 2, "both coffee facts match the query, was " + hits.size());
            require(hits.get(0).hits == 2 && hits.get(0).predicate.equals("brews"),
                    "the more-often-asserted fact ranks first on an equal-overlap tie");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // ── remove + purge ─────────────────────────────────

    private static void testRemoveAndPurge() throws Exception {
        Path tmp = freshFile();
        try {
            KnowledgeGraphService kg = new KnowledgeGraphService(tmp);
            KnowledgeGraphService.Triple t = kg.add("user", "likes", "coffee", "manual");
            kg.add("user", "dislikes", "decaf coffee", "manual");
            kg.add("user", "plays", "tennis", "manual");

            require(kg.removeById(t.id), "removeById finds and removes the triple");
            require(!kg.removeById("nope"), "removeById of an unknown id returns false");
            require(kg.size() == 2, "one removed, two remain");

            int n = kg.removeByTopic("coffee");
            require(n == 1, "removeByTopic drops the remaining coffee fact, was " + n);
            require(kg.size() == 1, "only the tennis fact survives");

            // The predicate (a generic verb phrase) must NOT participate in topic
            // deletion — "forget likes" shouldn't nuke "user | likes | tea".
            kg.add("user", "likes", "tea", "manual");
            require(kg.removeByTopic("likes") == 0, "removeByTopic ignores the predicate field");
            require(kg.size() == 2, "the tea fact survives a predicate-only topic match");

            kg.purgeAll();
            require(kg.size() == 0, "purge empties the store");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // ── persistence across reload ──────────────────────

    private static void testPersistenceReload() throws Exception {
        Path tmp = freshFile();
        try {
            KnowledgeGraphService kg = new KnowledgeGraphService(tmp);
            kg.add("user", "is allergic to", "peanuts", "manual");
            kg.add("user", "is allergic to", "peanuts", "manual"); // re-assert → hits=2, rewrite

            KnowledgeGraphService reopened = new KnowledgeGraphService(tmp);
            require(reopened.size() == 1, "store reloads with the deduped triple (no duplicate rows)");
            KnowledgeGraphService.Triple t = reopened.all().get(0);
            require(t.object.equals("peanuts"), "triple content survived the reload");
            require(t.hits == 2, "the re-assert count survived, was " + t.hits);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // ── LLM extraction (deterministic stub) ────────────

    private static void testExtractInto() throws Exception {
        Path tmp = freshFile();
        try {
            KnowledgeGraphService kg = new KnowledgeGraphService(tmp);
            AgentLlm stub = (sys, user) -> {
                require(sys.contains("knowledge-graph triples"), "extraction uses the KG system prompt");
                return "Here are the facts:\n"
                     + "user | drinks | green tea\n"
                     + "- user | works at | a startup\n"
                     + "(no other durable facts)";  // non-triple line → ignored
            };
            int added = kg.extractInto("I drink green tea every morning and I work at a startup.", "memory:auto", stub);
            require(added == 2, "two new triples extracted, was " + added);
            require(kg.size() == 2, "store holds the two facts");

            int again = kg.extractInto("same text", "memory:auto", stub);
            require(again == 0, "re-extracting the same facts adds nothing new (dedup)");
            require(kg.size() == 2, "store size unchanged after a duplicate extraction");

            // A failing engine must propagate (so the caller can report it), not swallow.
            AgentLlm boom = (sys, user) -> { throw new RuntimeException("engine down"); };
            boolean threw = false;
            try { kg.extractInto("anything", "x", boom); } catch (Exception e) { threw = true; }
            require(threw, "a failed extraction propagates the exception");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    // ── Helpers ────────────────────────────────────────

    private static Path freshFile() throws IOException {
        Path tmp = Files.createTempFile("kg-", ".ndjson");
        Files.deleteIfExists(tmp); // start from no file so the service creates it
        return tmp;
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}
