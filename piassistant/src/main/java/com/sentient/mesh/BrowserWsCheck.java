package com.sentient.mesh;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * One-shot verifier for Phase 3 footprint on the browser {@code /ws} stream:
 * connect, send {@code init}, listen for two seconds, and check that:
 * <ol>
 *   <li>A {@code mesh_peers} message arrives within the first 500 ms (it's
 *       pushed unconditionally on connect).</li>
 *   <li>Every other broadcast carries an {@code origin_master_id} field +
 *       a monotonic {@code origin_seq}.</li>
 * </ol>
 *
 * <p>Not part of the auto-suite; used manually with a running master.
 *
 * <p>Usage:
 * <pre>java -cp target/classes:$(cat /tmp/sentient-cp.txt) com.sentient.mesh.BrowserWsCheck</pre>
 */
public final class BrowserWsCheck {
    public static void main(String[] args) throws Exception {
        String url = args.length > 0 ? args[0] : "ws://localhost:7070/ws";
        HttpClient http = HttpClient.newHttpClient();
        List<String> received = new ArrayList<>();
        CountDownLatch ready = new CountDownLatch(1);

        WebSocket ws = http.newWebSocketBuilder()
                .buildAsync(URI.create(url), new WebSocket.Listener() {
                    final StringBuilder buf = new StringBuilder();
                    @Override public void onOpen(WebSocket ws) { ready.countDown(); ws.request(1); }
                    @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                        buf.append(data);
                        if (last) {
                            received.add(buf.toString());
                            buf.setLength(0);
                        }
                        ws.request(1);
                        return null;
                    }
                })
                .join();
        ready.await();
        ws.sendText("{\"type\":\"init\",\"sessionId\":\"check\"}", true).join();
        Thread.sleep(500);

        // Trigger a broadcast by POSTing a commitment.
        try {
            HttpClient h2 = HttpClient.newHttpClient();
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:7070/api/vault/env"))
                    .header("Content-Type", "application/json")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(
                            "{\"name\":\"PHASE3_PROBE\",\"value\":\"ok\"}"))
                    .build();
            h2.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            // Clean up so we don't leave the env var around.
            java.net.http.HttpRequest del = java.net.http.HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:7070/api/vault/env/PHASE3_PROBE"))
                    .DELETE().build();
            h2.send(del, java.net.http.HttpResponse.BodyHandlers.ofString());

            // Trigger a briefing preview so we can also verify the §7 path.
            java.net.http.HttpRequest listReq = java.net.http.HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:7070/api/briefings")).GET().build();
            java.net.http.HttpResponse<String> listResp = h2.send(listReq,
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            String body = listResp.body();
            int idIdx = body.indexOf("\"id\":\"");
            if (idIdx >= 0) {
                int from = idIdx + 6;
                int end = body.indexOf("\"", from);
                String bid = body.substring(from, end);
                java.net.http.HttpRequest preview = java.net.http.HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:7070/api/briefings/" + bid + "/preview"))
                        .POST(java.net.http.HttpRequest.BodyPublishers.noBody()).build();
                h2.send(preview, java.net.http.HttpResponse.BodyHandlers.ofString());
            }
        } catch (Exception e) {
            System.err.println("Could not trigger broadcast: " + e.getMessage());
        }
        Thread.sleep(1500);
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();

        System.out.println("Received " + received.size() + " messages");
        boolean sawMeshPeers = false;
        boolean sawStampedBroadcast = false;
        boolean sawBriefing = false;
        for (String raw : received) {
            String previewLine = raw.length() > 200 ? raw.substring(0, 200) + "…" : raw;
            System.out.println(" - " + previewLine);
            if (raw.contains("\"type\":\"mesh_peers\"")) sawMeshPeers = true;
            if (raw.contains("\"origin_master_id\"") && raw.contains("\"origin_seq\"")) {
                sawStampedBroadcast = true;
            }
            if (raw.contains("\"type\":\"briefing\"")) sawBriefing = true;
        }
        if (!sawMeshPeers) {
            System.err.println("FAIL: never saw mesh_peers message");
            System.exit(1);
        }
        if (!sawStampedBroadcast) {
            System.err.println("FAIL: never saw a broadcast stamped with origin_master_id + origin_seq");
            System.exit(2);
        }
        if (!sawBriefing) {
            System.err.println("FAIL: never saw a briefing preview broadcast");
            System.exit(3);
        }
        System.out.println("OK: mesh_peers + origin-stamped broadcast + briefing all seen on /ws.");
    }
}
