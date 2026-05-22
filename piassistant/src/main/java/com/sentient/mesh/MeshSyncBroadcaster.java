package com.sentient.mesh;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Live-gossip fan-out for the Phase 2 mesh. Sits on the
 * {@link ReplicatedDoc.OpListener} hook and pushes every newly-applied op out
 * to all currently-connected peers as a single-op {@code ops} message.
 *
 * <p>One instance per master. The broadcaster owns no transport itself — it
 * holds a map of {@code peerMasterId -> Consumer<JsonObject>} (a "send to that
 * peer" lambda). Both sides of the connection register a peer when they
 * reach the AUTHED state and unregister on close.
 *
 * <p>Loop prevention is trivial: every op carries an
 * {@link Op#origin originMasterId}, and we skip sending the op back to the
 * peer that {@code origin} identifies. {@link ReplicatedDoc#applyRemote(Op)}
 * is also idempotent (the op's HLC is its dedup key), so even if a slightly
 * weirder topology causes the same op to arrive twice, the second delivery
 * is a no-op.
 *
 * <p>Send failures are swallowed silently — a dead transport is the
 * connection layer's problem to detect + unregister, not ours.
 */
public final class MeshSyncBroadcaster implements ReplicatedDoc.OpListener {

    /**
     * Map of peer master id → "send to that peer" sender. A peer can have at
     * most one active sender; if a second connection comes in (e.g. inbound
     * arrives while we still have a stale outbound dangling) the older one
     * is replaced.
     */
    private final Map<String, Consumer<JsonObject>> peers = new ConcurrentHashMap<>();

    /**
     * Register a freshly-AUTHED peer. The {@code sender} is invoked from
     * the mutating thread that emitted the op; implementations should be
     * fast + non-blocking (the existing Javalin {@code ctx.send} + Java
     * HttpClient {@code WebSocket.sendText} both queue + return immediately).
     */
    public void register(String peerMasterId, Consumer<JsonObject> sender) {
        if (peerMasterId == null || peerMasterId.isEmpty() || sender == null) return;
        peers.put(peerMasterId, sender);
    }

    /**
     * Drop a peer. {@code sender} must be the same lambda passed to
     * {@link #register} — if a newer connection has already replaced this
     * one, the unregister is ignored (so we don't kill a fresh link by
     * accident when the older one tears down later).
     */
    public void unregister(String peerMasterId, Consumer<JsonObject> sender) {
        if (peerMasterId == null || sender == null) return;
        peers.remove(peerMasterId, sender);
    }

    /** Number of currently-registered peers (for diagnostics / UI). */
    public int connectedPeerCount() {
        return peers.size();
    }

    /** Snapshot of currently-connected peer master ids. */
    public java.util.Set<String> connectedPeers() {
        return new java.util.HashSet<>(peers.keySet());
    }

    /**
     * Whether a peer is currently in the live-gossip set. Used by
     * {@link MeshService#maintainPeerConnections()} to skip peers we
     * already have an outbound connection to.
     */
    public boolean isConnected(String peerMasterId) {
        return peers.containsKey(peerMasterId);
    }

    @Override
    public void onOp(Op op, boolean isLocal) {
        if (op == null || peers.isEmpty()) return;
        JsonObject msg = buildOpsMessage(op);
        for (Map.Entry<String, Consumer<JsonObject>> e : peers.entrySet()) {
            // Skip sending the op back to its origin.
            if (op.origin != null && op.origin.equals(e.getKey())) continue;
            try { e.getValue().accept(msg); }
            catch (Exception ignored) {}
        }
    }

    private static JsonObject buildOpsMessage(Op op) {
        JsonObject msg = new JsonObject();
        msg.addProperty("type", MeshSyncProtocol.MSG_OPS);
        JsonArray arr = new JsonArray();
        arr.add(op.toJson());
        msg.add("ops", arr);
        msg.addProperty("done", true);
        return msg;
    }
}
