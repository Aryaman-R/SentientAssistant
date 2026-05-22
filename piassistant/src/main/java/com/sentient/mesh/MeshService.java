package com.sentient.mesh;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-master mesh service. Owns the peer registry, the
 * {@link MeshSyncBroadcaster} (the live-gossip fan-out), and a scheduled
 * reconnect loop that keeps an outbound {@link MeshSyncClient} open to every
 * paired peer.
 *
 * <p>Phase 2 final shape:
 * <ul>
 *   <li><b>Gossip</b>: every {@link ReplicatedDoc} mutation flows through the
 *       broadcaster's {@link ReplicatedDoc.OpListener} hook to every connected
 *       peer (inbound or outbound, doesn't matter — both sides register their
 *       sender lambda after reaching AUTHED).</li>
 *   <li><b>Reconnect</b>: {@link #maintainPeerConnections()} schedules a
 *       periodic dial for every peer in the registry that the broadcaster
 *       doesn't currently see. Jittered exponential backoff, capped at 60 s.</li>
 *   <li><b>Pairing</b>: still one-shot REST + {@link #generatePairingPhrase()}
 *       on the initiator, {@link MeshSyncClient#pairWith(String)} on the joiner.</li>
 * </ul>
 */
public final class MeshService {

    private final ReplicatedDoc doc;
    private final PeerRegistry registry;
    private final MeshSyncBroadcaster broadcaster;
    private MeshDiscovery discovery;

    /** Per-peer outbound connection state (keepalive client + backoff bookkeeping). */
    private final Map<String, OutboundLink> outboundLinks = new ConcurrentHashMap<>();

    /** Tracks failed dial attempts to compute backoff. */
    private final Map<String, BackoffState> backoff = new ConcurrentHashMap<>();

    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> maintainTask;
    private volatile boolean maintainEnabled = false;

    public MeshService(ReplicatedDoc doc, PeerRegistry registry) {
        if (doc == null) throw new IllegalArgumentException("doc required");
        if (registry == null) throw new IllegalArgumentException("registry required");
        this.doc = doc;
        this.registry = registry;
        this.broadcaster = new MeshSyncBroadcaster();
        // Wire the broadcaster up as the doc's op listener so local mutations
        // are pushed to every connected peer (loop-prevented by op.origin).
        doc.setOpListener(broadcaster);
    }

    public String masterId() { return doc.originMasterId(); }
    public ReplicatedDoc doc() { return doc; }
    public PeerRegistry registry() { return registry; }
    public MeshSyncBroadcaster broadcaster() { return broadcaster; }
    public MeshDiscovery discovery() { return discovery; }

    /**
     * Hand the mesh service an already-constructed discovery object. Called
     * by WebServer once it knows the listening port. Optional — if never set,
     * mDNS is just not active and the UI's "discovered peers" list stays empty.
     */
    public void setDiscovery(MeshDiscovery d) { this.discovery = d; }

    /**
     * Public-safe snapshot for the UI: master id + every paired peer
     * (no signing keys) + simple counts. Hits {@link PeerRegistry#diagnostics()}
     * for the pending-phrase count, which is otherwise hidden.
     */
    public JsonObject infoJson() {
        JsonObject o = new JsonObject();
        o.addProperty("masterId", masterId());
        o.addProperty("phase", 2);
        o.addProperty("phaseNote",
                "Phase 2: live gossip + reconnect with backoff. "
                        + "Browser failover ships in Phase 3, mDNS in Phase 4.");
        JsonArray peers = new JsonArray();
        for (PeerRegistry.Peer p : registry.sortedByMasterId()) {
            JsonObject pj = p.toPublicJson();
            pj.addProperty("connected", broadcaster.isConnected(p.masterId));
            peers.add(pj);
        }
        o.add("peers", peers);
        o.addProperty("peerCount", peers.size());
        o.addProperty("connectedCount", broadcaster.connectedPeerCount());
        o.addProperty("pendingPhrases", registry.pendingCount());

        Map<String, Object> stateDiag = doc.state().diagnostics();
        JsonObject sd = new JsonObject();
        for (Map.Entry<String, Object> e : stateDiag.entrySet()) {
            Object v = e.getValue();
            if (v instanceof Number n) sd.addProperty(e.getKey(), n);
            else sd.addProperty(e.getKey(), v == null ? "" : v.toString());
        }
        o.add("state", sd);
        o.addProperty("opLogPath", doc.log().path().toString());

        // Phase 4 discovery diagnostics — empty/safe defaults if mDNS isn't up.
        JsonObject disc = new JsonObject();
        if (discovery != null) {
            for (Map.Entry<String, Object> e : discovery.diagnostics().entrySet()) {
                Object v = e.getValue();
                if (v instanceof Number n) disc.addProperty(e.getKey(), n);
                else if (v instanceof Boolean b) disc.addProperty(e.getKey(), b);
                else disc.addProperty(e.getKey(), v == null ? "" : v.toString());
            }
        } else {
            disc.addProperty("running", false);
            disc.addProperty("lastError", "discovery not initialised");
            disc.addProperty("discoveredCount", 0);
        }
        o.add("discovery", disc);
        return o;
    }

    /** Pending pairing phrases — for the Phase 2 joiner to verify against. */
    public String generatePairingPhrase() {
        return registry.createPendingPhrase();
    }

    // ── Reconnect loop ─────────────────────────────────

    /**
     * Start the periodic reconnect task. Idempotent — calling twice is a
     * no-op. The scheduler thread is daemon so it doesn't block JVM exit.
     */
    public synchronized void startMaintenance() {
        if (maintainEnabled) return;
        maintainEnabled = true;
        if (scheduler == null) {
            scheduler = Executors.newScheduledThreadPool(1, r -> {
                Thread t = new Thread(r, "mesh-reconnect");
                t.setDaemon(true);
                return t;
            });
        }
        // First dial happens after 2 s, then every 5 s.
        maintainTask = scheduler.scheduleAtFixedRate(this::maintainPeerConnections,
                2, 5, TimeUnit.SECONDS);
    }

    /**
     * Stop the periodic reconnect task + close every outbound link. Used by
     * tests + by clean shutdown. Idempotent.
     */
    public synchronized void stopMaintenance() {
        maintainEnabled = false;
        if (maintainTask != null) {
            maintainTask.cancel(false);
            maintainTask = null;
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        // Close every active outbound link.
        for (Map.Entry<String, OutboundLink> e : outboundLinks.entrySet()) {
            try { e.getValue().close(); } catch (Exception ignored) {}
        }
        outboundLinks.clear();
        backoff.clear();
    }

    /**
     * Examine every paired peer; if no live outbound connection exists and
     * the backoff window has elapsed, dial. Designed to be cheap to call
     * frequently — the actual dial work is async on the HttpClient executor.
     */
    public void maintainPeerConnections() {
        if (!maintainEnabled) return;
        long now = System.currentTimeMillis();
        for (PeerRegistry.Peer peer : registry.sortedByMasterId()) {
            if (peer.url == null || peer.url.isEmpty()) continue;
            // Already connected (inbound or outbound)? Skip.
            if (broadcaster.isConnected(peer.masterId)) continue;
            // Already have an outbound dial in flight? Skip.
            OutboundLink existing = outboundLinks.get(peer.masterId);
            if (existing != null && existing.isAlive()) continue;
            // Backoff window not yet expired? Skip.
            BackoffState bs = backoff.get(peer.masterId);
            if (bs != null && bs.nextAttemptAtMs > now) continue;
            dialPeer(peer);
        }
    }

    private void dialPeer(PeerRegistry.Peer peer) {
        URI uri;
        try { uri = URI.create(peer.url); }
        catch (Exception e) { return; }
        MeshSyncClient client = new MeshSyncClient(this, uri);
        client.enableGossipMode(broadcaster);
        OutboundLink link = new OutboundLink(client);
        outboundLinks.put(peer.masterId, link);
        client.connectAuthenticated(peer.masterId).whenComplete((res, err) -> {
            if (err != null || res == null || !res.success) {
                bumpBackoff(peer.masterId);
                outboundLinks.remove(peer.masterId, link);
                try { client.close(); } catch (Exception ignored) {}
            } else {
                // Success — reset backoff. Link stays in map; we'll prune
                // when isAlive() flips false (on close).
                backoff.remove(peer.masterId);
            }
        });
    }

    private void bumpBackoff(String peerId) {
        BackoffState bs = backoff.compute(peerId, (k, v) -> {
            if (v == null) v = new BackoffState();
            v.attempts++;
            // Exponential: 1s, 2s, 4s, 8s, 16s, 32s, 60s (cap).
            long base = Math.min(60_000L, 1_000L << Math.min(6, v.attempts - 1));
            // Jitter ±25% so two masters reconnecting after a flap don't lockstep.
            long jitter = (long) (base * 0.25 * (Math.random() * 2 - 1));
            v.nextAttemptAtMs = System.currentTimeMillis() + base + jitter;
            return v;
        });
        // bs unused below — assignment was just for the side-effect.
        if (bs == null) return;
    }

    private static final class OutboundLink {
        final MeshSyncClient client;
        OutboundLink(MeshSyncClient c) { this.client = c; }
        boolean isAlive() { return !client.isClosed(); }
        void close() { client.close(); }
    }

    private static final class BackoffState {
        int attempts;
        long nextAttemptAtMs;
    }

    // ── Diagnostics helpers ─────────────────────────────

    public Map<String, Object> diagnostics() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("masterId", masterId());
        out.put("peers", registry.diagnostics());
        out.put("connectedPeers", broadcaster.connectedPeers());
        out.put("state", doc.state().diagnostics());
        return out;
    }

    /**
     * Test-only hook: route the doc's op listener through this listener
     * instead of the broadcaster. Used by older Phase 1 tests; production
     * code should not call this.
     */
    public void setOpListener(ReplicatedDoc.OpListener listener) {
        doc.setOpListener(listener);
    }

    /**
     * Phase 1 stub for redeem — preserved for backward compatibility with
     * the original test surface. Phase 2 has the real flow via
     * {@link MeshSyncClient#pairWith}.
     */
    public Integer redeemPairingPhraseStub(String phrase) {
        byte[] key = registry.redeemPhrase(phrase);
        return key == null ? null : key.length;
    }
}
