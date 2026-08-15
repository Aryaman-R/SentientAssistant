package com.sentient.service;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Offline self-test for {@link ChatHistoryStore}. Run via SelfTestRunner
 * (mvn package) or directly:
 *   java -cp target/classes com.sentient.service.ChatHistorySelfTest
 */
public final class ChatHistorySelfTest {

    public static void main(String[] args) {
        try {
            testAppendAndSnapshot();
            testSessionIsolation();
            testTrimToMaxTurns();
            testSeedIfEmpty();
            testClearAndDefaultKey();
            testLruEviction();
            testErrorReplyHelper();
            testConcurrentAppends();
            System.out.println("[ChatHistorySelfTest] all checks PASSED");
        } catch (AssertionError e) {
            System.err.println("[ChatHistorySelfTest] FAILED: " + e.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("[ChatHistorySelfTest] ERROR: " + e);
            e.printStackTrace();
            System.exit(2);
        }
    }

    private static void testAppendAndSnapshot() {
        ChatHistoryStore store = new ChatHistoryStore();
        store.appendTurn("s1", "hello", "hi there");
        List<JsonObject> snap = store.snapshot("s1");
        require(snap.size() == 2, "one turn = 2 messages, got " + snap.size());
        require("user".equals(snap.get(0).get("role").getAsString()), "first message is user");
        require("hi there".equals(snap.get(1).get("content").getAsString()), "assistant content kept");
        // snapshot is a copy — mutating it must not affect the store
        snap.clear();
        require(store.snapshot("s1").size() == 2, "snapshot must be a defensive copy");
    }

    private static void testSessionIsolation() {
        ChatHistoryStore store = new ChatHistoryStore();
        store.appendTurn("a", "question a", "answer a");
        store.appendTurn("b", "question b", "answer b");
        require(store.snapshot("a").size() == 2, "session a has its own turns");
        require(store.snapshot("b").size() == 2, "session b has its own turns");
        require("answer a".equals(store.snapshot("a").get(1).get("content").getAsString()),
                "session a content not leaked from b");
        store.clear("a");
        require(store.isEmpty("a"), "clearing a empties a");
        require(!store.isEmpty("b"), "clearing a leaves b intact");
    }

    private static void testTrimToMaxTurns() {
        ChatHistoryStore store = new ChatHistoryStore();
        for (int i = 0; i < ChatHistoryStore.MAX_TURNS + 5; i++) {
            store.appendTurn("s", "q" + i, "a" + i);
        }
        List<JsonObject> snap = store.snapshot("s");
        require(snap.size() == ChatHistoryStore.MAX_TURNS * 2,
                "trimmed to MAX_TURNS pairs, got " + snap.size());
        require(("q5").equals(snap.get(0).get("content").getAsString()),
                "oldest turns dropped first (expected q5 first, got "
                        + snap.get(0).get("content").getAsString() + ")");
        require("user".equals(snap.get(0).get("role").getAsString()),
                "trim keeps user/assistant pairing intact");
    }

    private static void testSeedIfEmpty() {
        ChatHistoryStore store = new ChatHistoryStore();
        List<JsonObject> seed = new ArrayList<>();
        seed.add(ChatHistoryStore.message("user", "old question"));
        seed.add(ChatHistoryStore.message("assistant", "old answer"));
        store.seedIfEmpty("s", seed);
        require(store.snapshot("s").size() == 2, "seed applied to empty session");

        store.appendTurn("s", "new q", "new a");
        List<JsonObject> seed2 = new ArrayList<>();
        seed2.add(ChatHistoryStore.message("user", "should not apply"));
        seed2.add(ChatHistoryStore.message("assistant", "should not apply"));
        store.seedIfEmpty("s", seed2);
        List<JsonObject> snap = store.snapshot("s");
        require(snap.size() == 4, "seed must not replace live history");
        require("old question".equals(snap.get(0).get("content").getAsString()),
                "live history preserved after no-op seed");

        // oversized seed gets trimmed like normal history
        List<JsonObject> big = new ArrayList<>();
        for (int i = 0; i < (ChatHistoryStore.MAX_TURNS + 3) * 2; i += 2) {
            big.add(ChatHistoryStore.message("user", "u" + i));
            big.add(ChatHistoryStore.message("assistant", "a" + i));
        }
        store.seedIfEmpty("fresh", big);
        require(store.snapshot("fresh").size() == ChatHistoryStore.MAX_TURNS * 2,
                "oversized seed trimmed to cap");
    }

    private static void testClearAndDefaultKey() {
        ChatHistoryStore store = new ChatHistoryStore();
        store.appendTurn(null, "q", "a");
        store.appendTurn("", "q2", "a2");
        store.appendTurn("default", "q3", "a3");
        require(store.snapshot(null).size() == 6, "null/blank/'default' share one session");
        store.clearAll();
        require(store.isEmpty(null) && store.isEmpty("x"), "clearAll empties everything");
    }

    private static void testLruEviction() {
        ChatHistoryStore store = new ChatHistoryStore();
        for (int i = 0; i < ChatHistoryStore.MAX_SESSIONS + 10; i++) {
            store.appendTurn("sess" + i, "q", "a");
        }
        require(store.isEmpty("sess0"), "oldest session evicted past MAX_SESSIONS");
        require(!store.isEmpty("sess" + (ChatHistoryStore.MAX_SESSIONS + 9)),
                "newest session retained");
    }

    private static void testErrorReplyHelper() {
        require(ChatHistoryStore.isErrorReply(null), "null is an error reply");
        require(ChatHistoryStore.isErrorReply("Error: gateway down"), "Error: prefix detected");
        require(ChatHistoryStore.isErrorReply("Sorry, the AI service returned an error"),
                "Sorry, prefix detected");
        require(!ChatHistoryStore.isErrorReply("All good"), "normal reply is not an error");
    }

    private static void testConcurrentAppends() throws Exception {
        ChatHistoryStore store = new ChatHistoryStore();
        Thread[] threads = new Thread[4];
        for (int t = 0; t < threads.length; t++) {
            final int id = t;
            threads[t] = new Thread(() -> {
                for (int i = 0; i < 200; i++) {
                    store.appendTurn("shared", "q" + id + "-" + i, "a" + id + "-" + i);
                    store.snapshot("shared");
                }
            });
            threads[t].start();
        }
        for (Thread t : threads) t.join(10_000);
        List<JsonObject> snap = store.snapshot("shared");
        require(snap.size() == ChatHistoryStore.MAX_TURNS * 2,
                "store consistent after concurrent appends, got " + snap.size());
        for (int i = 0; i < snap.size(); i += 2) {
            require("user".equals(snap.get(i).get("role").getAsString()),
                    "pairing intact under concurrency at index " + i);
        }
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}
