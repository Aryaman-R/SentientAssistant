package com.sentient.mesh;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Phase 2 gossip integration test. Boots two real Javalin masters in-JVM,
 * pairs them, then opens a long-lived gossip connection from B → A. After
 * the handshake + initial sync, every subsequent mutation on either side
 * must propagate via the broadcaster within a fraction of a second.
 *
 * <p>What this proves:
 * <ol>
 *   <li>Pair + first vector/ops round works (covered by
 *       {@link MeshSyncScenario}, re-asserted here).</li>
 *   <li>After enabling gossip mode the WebSocket stays open instead of
 *       closing; both sides' broadcasters carry future ops live.</li>
 *   <li>An op originating on A flows from A's broadcaster → the inbound
 *       session on A → B (idempotent applyRemote on B).</li>
 *   <li>An op originating on B flows from B's broadcaster → the outbound
 *       client → A.</li>
 *   <li>The {@code op.origin} loop-prevention works: a third master C is
 *       *not* required for this test, but the broadcaster still has to
 *       skip the op's origin to avoid bouncing ops back.</li>
 *   <li>Closing the client cleanly deregisters from both sides' broadcasters.</li>
 * </ol>
 */
public final class MeshGossipScenario {

    public static void main(String[] args) throws Exception {
        try {
            testGossipBothDirections();
            testReconnectViaMaintenance();
            System.out.println("[MeshGossipScenario] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[MeshGossipScenario] FAILED: " + ae.getMessage());
            ae.printStackTrace(System.err);
            System.exit(1);
        } catch (Exception e) {
            System.err.println("[MeshGossipScenario] ERROR: " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(2);
        }
    }

    // ── Test 1: ops gossip live in both directions ──

    private static void testGossipBothDirections() throws Exception {
        try (TestMaster a = TestMaster.boot("GA"); TestMaster b = TestMaster.boot("GB")) {
            // Pair A↔B with a long-lived gossip client on B.
            String phrase = a.mesh.generatePairingPhrase();

            MeshSyncClient client = new MeshSyncClient(b.mesh,
                    URI.create("ws://127.0.0.1:" + a.port + "/mesh-sync"));
            client.enableGossipMode(b.mesh.broadcaster());

            MeshSyncClient.Result r = client.pairWith(phrase).get(15, TimeUnit.SECONDS);
            require(r.success, "pair: " + (r.errorCode == null ? "ok" : r.errorCode));

            // Wait for both sides to register with their broadcasters.
            waitFor(2_000, () -> b.mesh.broadcaster().isConnected(a.masterId)
                    && a.mesh.broadcaster().isConnected(b.masterId));
            require(b.mesh.broadcaster().isConnected(a.masterId),
                    "B's broadcaster sees A as live");
            require(a.mesh.broadcaster().isConnected(b.masterId),
                    "A's broadcaster sees B as live");

            // Mutate on A → expect to propagate to B via gossip.
            a.doc.setLwwString("profile.username", "gossip-from-A");
            waitFor(2_000, () -> "gossip-from-A".equals(
                    b.doc.state().lwwString("profile.username", "")));
            require("gossip-from-A".equals(b.doc.state().lwwString("profile.username", "")),
                    "B saw A's mutation via gossip; got "
                            + b.doc.state().lwwString("profile.username", ""));

            // Mutate on B → expect to propagate to A via gossip.
            b.doc.addToSet("profile.goals", "ship phase 2");
            waitFor(2_000, () -> a.doc.state().orsetContains("profile.goals", "ship phase 2"));
            require(a.doc.state().orsetContains("profile.goals", "ship phase 2"),
                    "A saw B's gossip add");

            // Several rapid mutations on both sides should all propagate.
            for (int i = 0; i < 5; i++) {
                a.doc.addToSet("profile.habits", "a-habit-" + i);
                b.doc.addToSet("profile.habits", "b-habit-" + i);
            }
            waitFor(3_000, () ->
                    a.doc.state().orsetMembers("profile.habits").size() >= 10
                            && b.doc.state().orsetMembers("profile.habits").size() >= 10);
            require(a.doc.state().orsetMembers("profile.habits").size() == 10,
                    "A has all 10 habits, got " + a.doc.state().orsetMembers("profile.habits").size());
            require(b.doc.state().orsetMembers("profile.habits").size() == 10,
                    "B has all 10 habits, got " + b.doc.state().orsetMembers("profile.habits").size());

            // Clean close — both broadcasters should drop the peer.
            client.close();
            waitFor(2_000, () -> !b.mesh.broadcaster().isConnected(a.masterId)
                    && !a.mesh.broadcaster().isConnected(b.masterId));
            require(!b.mesh.broadcaster().isConnected(a.masterId),
                    "B's broadcaster dropped A after close");
            require(!a.mesh.broadcaster().isConnected(b.masterId),
                    "A's broadcaster dropped B after close");

            System.out.println("[MeshGossipScenario] gossip both ways + clean teardown OK");
        }
    }

    // ── Test 2: reconnect via MeshService.maintainPeerConnections() ──

    private static void testReconnectViaMaintenance() throws Exception {
        try (TestMaster a = TestMaster.boot("MA"); TestMaster b = TestMaster.boot("MB")) {
            // Step 1: pair so B has A's HMAC key.
            String phrase = a.mesh.generatePairingPhrase();
            try (MeshSyncClient c = new MeshSyncClient(b.mesh,
                    URI.create("ws://127.0.0.1:" + a.port + "/mesh-sync"))) {
                MeshSyncClient.Result r = c.pairWith(phrase).get(15, TimeUnit.SECONDS);
                require(r.success, "initial pair");
            }

            // Step 2: stuff the peer URL on B so maintenance can dial.
            PeerRegistry.Peer storedA = b.mesh.registry().get(a.masterId);
            require(storedA != null, "B has A in registry");
            b.mesh.registry().upsert(a.masterId,
                    "ws://127.0.0.1:" + a.port + "/mesh-sync",
                    storedA.key());

            // Step 3: kick maintenance on B; it should dial A and bring up
            // an outbound gossip link.
            b.mesh.startMaintenance();
            try {
                waitFor(8_000, () -> b.mesh.broadcaster().isConnected(a.masterId));
                require(b.mesh.broadcaster().isConnected(a.masterId),
                        "B's maintenance dialed + connected to A");

                // Step 4: mutate on A — B should see it via the maintenance-dialed link.
                a.doc.setLwwString("profile.username", "reconnect-A");
                waitFor(3_000, () -> "reconnect-A".equals(
                        b.doc.state().lwwString("profile.username", "")));
                require("reconnect-A".equals(b.doc.state().lwwString("profile.username", "")),
                        "B saw A's mutation via maintenance-managed gossip");
                System.out.println("[MeshGossipScenario] maintenance reconnect + gossip OK");
            } finally {
                b.mesh.stopMaintenance();
            }
        }
    }

    // ── Helpers ──

    private static void waitFor(long timeoutMs, java.util.function.BooleanSupplier cond)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(50);
        }
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    // ── TestMaster — pared-down copy of MeshSyncScenario.TestMaster ──

    private static final class TestMaster implements AutoCloseable {
        io.javalin.Javalin app;
        MeshService mesh;
        ReplicatedDoc doc;
        String masterId;
        int port;
        Path tempHome;

        static TestMaster boot(String label) throws IOException {
            Path home = Files.createTempDirectory("mesh-gossip-" + label + "-");
            Path oplogPath = home.resolve(".sentient_mesh_oplog.ndjson");
            Path peersPath = home.resolve(".sentient_mesh_peers.json");
            Path masterIdPath = home.resolve(".sentient_master_id");
            String masterId = MasterId.load(masterIdPath);

            OpLog log = new OpLog(oplogPath);
            ReplicatedDoc doc = new ReplicatedDoc(masterId, log);
            doc.load();
            PeerRegistry registry = new PeerRegistry(peersPath);
            MeshService mesh = new MeshService(doc, registry);

            io.javalin.Javalin app = io.javalin.Javalin.create();
            Map<String, MeshSyncSession> sessions = new HashMap<>();
            app.ws("/mesh-sync", ws -> {
                ws.onConnect(ctx -> {
                    MeshSyncSession sess = new MeshSyncSession(mesh, out -> {
                        try { ctx.send(out.toString()); }
                        catch (Exception ignored) {}
                    });
                    sessions.put(ctx.sessionId(), sess);
                });
                ws.onClose(ctx -> {
                    MeshSyncSession sess = sessions.remove(ctx.sessionId());
                    if (sess != null) sess.close();
                });
                ws.onMessage(ctx -> {
                    MeshSyncSession sess = sessions.get(ctx.sessionId());
                    if (sess == null) return;
                    try {
                        JsonObject m = JsonParser.parseString(ctx.message()).getAsJsonObject();
                        sess.onMessage(m);
                    } catch (Exception ignored) {}
                });
            });
            app.start(0);

            TestMaster tm = new TestMaster();
            tm.app = app;
            tm.mesh = mesh;
            tm.doc = doc;
            tm.masterId = masterId;
            tm.port = app.port();
            tm.tempHome = home;
            return tm;
        }

        @Override
        public void close() {
            try { mesh.stopMaintenance(); } catch (Exception ignored) {}
            try { app.stop(); } catch (Exception ignored) {}
            try { Files.deleteIfExists(tempHome.resolve(".sentient_mesh_oplog.ndjson")); } catch (Exception ignored) {}
            try { Files.deleteIfExists(tempHome.resolve(".sentient_mesh_peers.json")); } catch (Exception ignored) {}
            try { Files.deleteIfExists(tempHome.resolve(".sentient_master_id")); } catch (Exception ignored) {}
            try { Files.deleteIfExists(tempHome); } catch (Exception ignored) {}
        }

        private TestMaster() {}
    }
}
