package com.sentient.service;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * Self-test for the STRETCH §14 conversation DAG. Runs end-to-end against a
 * sandboxed file: append a few turns, branch off a midpoint, verify both
 * branches resolve to distinct head ids that share the same prefix, and that
 * a process restart (a fresh {@link ChatGraphStore} pointed at the same file)
 * sees every previously-appended node.
 */
public final class ChatGraphSelfTest {

    public static void main(String[] args) throws Exception {
        try {
            testLinearAppend();
            testBranchAndAudit();
            testReloadFromDisk();
            testContentAddressedDedup();
            System.out.println("[ChatGraphSelfTest] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[ChatGraphSelfTest] FAILED: " + ae.getMessage());
            ae.printStackTrace(System.err);
            System.exit(1);
        } catch (Exception e) {
            System.err.println("[ChatGraphSelfTest] ERROR: " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(2);
        }
    }

    private static void testLinearAppend() throws IOException {
        Path tmp = Files.createTempFile("chat-graph-", ".ndjson");
        Files.deleteIfExists(tmp);
        ChatGraphStore g = new ChatGraphStore(tmp);
        String u1 = g.append("S1", "user", "hello", null, null, null, null);
        String a1 = g.append("S1", "assistant", "hi back", "groq", null, null, null);
        String u2 = g.append("S1", "user", "tell me a joke", null, null, null, null);
        String a2 = g.append("S1", "assistant", "why did…", "groq", List.of("CONTINUE_CONVERSATION"), null, null);
        require(g.all().size() == 4, "4 nodes total, got " + g.all().size());
        require(a2.equals(g.headFor("S1")), "head is latest append");
        require(g.pathToHead(a2).size() == 4, "path length 4");
        // Verify parent chain.
        List<JsonObject> path = g.pathToHead(a2);
        require(path.get(0).get("id").getAsString().equals(u1), "path[0] is u1");
        require(path.get(1).get("id").getAsString().equals(a1), "path[1] is a1");
        require(path.get(2).get("id").getAsString().equals(u2), "path[2] is u2");
        Files.deleteIfExists(tmp);
    }

    private static void testBranchAndAudit() throws IOException {
        Path tmp = Files.createTempFile("chat-graph-", ".ndjson");
        Files.deleteIfExists(tmp);
        ChatGraphStore g = new ChatGraphStore(tmp);
        String u1 = g.append("S2", "user", "Hi", null, null, null, null);
        String a1 = g.append("S2", "assistant", "Yo", "groq", null, null, null);
        String u2 = g.append("S2", "user", "go on", null, null, null, null);
        String a2 = g.append("S2", "assistant", "branch leaf A", "groq", null, null, null);

        // Branch: rewind head to a1, then append a new follow-up turn.
        require(g.setHead("S2", a1), "branch back to a1");
        String u2b = g.append("S2", "user", "different question", null, null, null, null);
        String a2b = g.append("S2", "assistant", "branch leaf B", "groq", null, null, null);
        require(!a2.equals(a2b), "two distinct leaves");
        require(g.pathToHead(a2).size() == 4, "leaf A path 4");
        require(g.pathToHead(a2b).size() == 4, "leaf B path 4");

        // Both branches share the same root + a1.
        require(g.pathToHead(a2).get(0).get("id").getAsString()
                        .equals(g.pathToHead(a2b).get(0).get("id").getAsString()),
                "shared root");
        require(g.pathToHead(a2).get(1).get("id").getAsString()
                        .equals(g.pathToHead(a2b).get(1).get("id").getAsString()),
                "shared a1");
        Files.deleteIfExists(tmp);
    }

    private static void testReloadFromDisk() throws IOException {
        Path tmp = Files.createTempFile("chat-graph-", ".ndjson");
        Files.deleteIfExists(tmp);
        {
            ChatGraphStore g = new ChatGraphStore(tmp);
            g.append("S3", "user", "alpha", null, null, null, null);
            g.append("S3", "assistant", "beta", "openclaw", null, null, null);
        }
        // New instance, same file.
        ChatGraphStore g2 = new ChatGraphStore(tmp);
        require(g2.all().size() == 2, "reloaded 2 nodes, got " + g2.all().size());
        require(g2.headFor("S3") != null, "head restored");
        Files.deleteIfExists(tmp);
    }

    private static void testContentAddressedDedup() throws IOException, InterruptedException {
        Path tmp = Files.createTempFile("chat-graph-", ".ndjson");
        Files.deleteIfExists(tmp);
        ChatGraphStore g = new ChatGraphStore(tmp);
        String n1 = g.append("S4", "user", "ping", null, null, null, null);
        // Wait one ms so the timestamp ticks; this is a normal-flow append.
        Thread.sleep(2);
        String n2 = g.append("S4", "user", "ping", null, null, null, null);
        // Different ts → different ids by construction. n1 and n2 must differ.
        require(!n1.equals(n2), "different timestamps produce different ids");
        require(g.all().size() == 2, "two nodes (timestamp differs)");
        Files.deleteIfExists(tmp);
    }

    private static void require(boolean c, String msg) {
        if (!c) throw new AssertionError(msg);
    }
}
