package com.sentient.mesh;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceEvent;
import javax.jmdns.ServiceInfo;
import javax.jmdns.ServiceListener;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase 4 mDNS auto-discovery for the mesh. Advertises this master as
 * {@code _sentient-master._tcp} on the local LAN and listens for the same
 * service type so the UI can offer one-click pair against discovered peers.
 *
 * <p>The advertised record carries:
 * <ul>
 *   <li>service name = first 12 chars of this master's UUID + hostname (unique
 *       even when two masters share a hostname);</li>
 *   <li>TXT properties: {@code masterId}, {@code path=/mesh-sync},
 *       {@code phase=2};</li>
 *   <li>port = the master's WebServer port (default 7070).</li>
 * </ul>
 *
 * <p>Multicast support is environment-dependent. This class swallows
 * initialisation failures (Docker, restrictive firewalls) and degrades to
 * "no peers ever discovered" rather than blowing up the rest of the app. Use
 * {@link #lastError()} to check whether mDNS came up successfully.
 */
public final class MeshDiscovery {

    /** Service type we advertise + listen on. */
    public static final String SERVICE_TYPE = "_sentient-master._tcp.local.";

    private final String masterId;
    private final int port;
    private final Map<String, Discovered> discovered = new ConcurrentHashMap<>();

    private JmDNS jmdns;
    private ServiceInfo advert;
    private ServiceListener listener;
    private volatile String lastError = null;

    public MeshDiscovery(String masterId, int port) {
        this.masterId = masterId;
        this.port = port;
    }

    /** A peer master we learned about via mDNS. */
    public static final class Discovered {
        public final String masterId;     // canonical id from TXT record (or "" if missing)
        public final String name;         // mDNS service instance name
        public final String host;         // resolved IP or hostname
        public final int port;
        public final long lastSeenMs;
        public final String wsUrl;        // pre-baked ws:// URL for the UI to copy

        public Discovered(String masterId, String name, String host, int port, long lastSeenMs, String wsUrl) {
            this.masterId = masterId == null ? "" : masterId;
            this.name = name == null ? "" : name;
            this.host = host == null ? "" : host;
            this.port = port;
            this.lastSeenMs = lastSeenMs;
            this.wsUrl = wsUrl == null ? "" : wsUrl;
        }
    }

    /**
     * Start advertising + listening. Idempotent — subsequent calls are no-ops.
     * On platforms where mDNS init fails (no multicast, no usable interface,
     * etc.) this sets {@link #lastError()} and returns; the rest of the app
     * keeps working without auto-discovery.
     */
    public synchronized void start() {
        if (jmdns != null) return;
        try {
            // Bind to the first non-loopback IPv4 address — JmDNS default
            // selection sometimes picks the loopback alone, which gives an
            // mDNS that nobody else can see.
            InetAddress bind = pickLanAddress();
            jmdns = (bind == null) ? JmDNS.create() : JmDNS.create(bind);

            // Advertise.
            Map<String, String> txt = new HashMap<>();
            txt.put("masterId", masterId);
            txt.put("path", "/mesh-sync");
            txt.put("phase", "2");
            String instance = "sentient-" + safeShort(masterId);
            advert = ServiceInfo.create(SERVICE_TYPE, instance, port, 0, 0, txt);
            jmdns.registerService(advert);

            // Listen.
            listener = new ServiceListener() {
                @Override public void serviceAdded(ServiceEvent ev) {
                    // resolveService is async; the resolver fires serviceResolved.
                    jmdns.requestServiceInfo(ev.getType(), ev.getName(), 1000);
                }
                @Override public void serviceRemoved(ServiceEvent ev) {
                    discovered.remove(ev.getName());
                }
                @Override public void serviceResolved(ServiceEvent ev) {
                    ServiceInfo info = ev.getInfo();
                    if (info == null) return;
                    // Skip our own advertisement.
                    String otherMasterId = info.getPropertyString("masterId");
                    if (otherMasterId == null) otherMasterId = "";
                    if (otherMasterId.equals(masterId)) return;
                    String host = "";
                    String[] hosts = info.getHostAddresses();
                    if (hosts != null && hosts.length > 0) host = hosts[0];
                    String wsUrl = "ws://" + host + ":" + info.getPort() + "/mesh-sync";
                    discovered.put(ev.getName(), new Discovered(
                            otherMasterId, ev.getName(), host, info.getPort(),
                            System.currentTimeMillis(), wsUrl));
                }
            };
            jmdns.addServiceListener(SERVICE_TYPE, listener);
            lastError = null;
            System.out.println("[MeshDiscovery] advertising " + SERVICE_TYPE + " as "
                    + instance + " on " + (bind == null ? "default-iface" : bind.getHostAddress())
                    + ":" + port);
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "" : e.getMessage());
            System.err.println("[MeshDiscovery] mDNS init failed (auto-discovery disabled): " + lastError);
            // Tidy up any half-initialised state.
            jmdns = null;
            advert = null;
            listener = null;
        }
    }

    /**
     * Stop advertising + close the mDNS responder. Safe to call multiple times.
     */
    public synchronized void stop() {
        try {
            if (jmdns != null) {
                if (advert != null) jmdns.unregisterService(advert);
                if (listener != null) jmdns.removeServiceListener(SERVICE_TYPE, listener);
                jmdns.close();
            }
        } catch (IOException e) {
            System.err.println("[MeshDiscovery] close failed: " + e.getMessage());
        } finally {
            jmdns = null;
            advert = null;
            listener = null;
            discovered.clear();
        }
    }

    /** Currently-visible peer masters (excluding ourselves). */
    public Collection<Discovered> snapshot() {
        return Collections.unmodifiableCollection(discovered.values());
    }

    /** Last init error, or {@code null} if mDNS is up. */
    public String lastError() { return lastError; }

    /** Whether the responder is up. */
    public boolean isRunning() { return jmdns != null; }

    /** Diagnostics snapshot for the UI / /api/mesh/info. */
    public Map<String, Object> diagnostics() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("running", isRunning());
        out.put("lastError", lastError == null ? "" : lastError);
        out.put("discoveredCount", discovered.size());
        return out;
    }

    // ── helpers ─────────────────────────────────────────

    private static InetAddress pickLanAddress() {
        try {
            List<NetworkInterface> ifs = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface ni : ifs) {
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                if (!ni.supportsMulticast()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a.isLoopbackAddress()) continue;
                    if (a.isLinkLocalAddress()) continue;
                    if (a instanceof java.net.Inet4Address) return a;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String safeShort(String s) {
        if (s == null) return "x";
        String cleaned = s.replaceAll("[^A-Za-z0-9]", "");
        return cleaned.length() > 12 ? cleaned.substring(0, 12) : cleaned;
    }

    // Test seam — simulate discovery without an actual mDNS round trip.
    void injectForTest(String name, Discovered d) {
        Objects.requireNonNull(d);
        discovered.put(name, d);
    }
}
