package com.sentient;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sentient.service.AuthService;
import com.sentient.service.AutomationService;
import com.sentient.service.CredentialVault;
import com.sentient.service.EgressClient;
import com.sentient.service.GoogleTasksService;
import com.sentient.service.GoogleCalendarService;
import com.sentient.service.GroqService;
import com.sentient.service.Listener;
import com.sentient.service.LocalLlmService;
import com.sentient.service.MemoryService;
import com.sentient.service.OpenClawConfigManager;
import com.sentient.service.OpenClawService;
import com.sentient.service.SetupService;
import com.sentient.service.SpotifyService;
import com.sentient.service.TailscaleService;
import com.sentient.service.TextToSpeech;
import com.sentient.util.ProfileManager;
import io.javalin.Javalin;
import io.javalin.http.staticfiles.Location;
import io.javalin.websocket.WsContext;

import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Embedded Javalin web server — replaces JavaFX UI.
 * Serves HTML/CSS/JS and provides WebSocket + REST endpoints.
 */
public class WebServer {

    private static final int PORT = 7070;
    private static final Pattern CMD_PATTERN = Pattern.compile("\\[CMD:(\\w+)(?::([^\\]]+))?\\]");

    private final Javalin app;
    private final Gson gson = new Gson();
    private final GroqService groq;
    private final OpenClawService openClaw;
    private final LocalLlmService localLlm;
    private final MemoryService memory;
    private final com.sentient.service.KnowledgeGraphService kg;
    private final OpenClawConfigManager openClawConfig;
    private final SpotifyService spotify;
    private final AutomationService automation;
    private final GoogleTasksService googleTasks;
    private final GoogleCalendarService googleCalendar;
    private final TailscaleService tailscale;
    private final AuthService auth;
    private final CredentialVault vault;
    private final SetupService setup;
    private final com.sentient.mesh.MeshService mesh;
    private final com.sentient.service.ChatGraphStore chatGraph;
    private final com.sentient.service.EventLog eventLog;
    private final com.sentient.service.BriefingService briefings;
    private final com.sentient.service.InsightService insights;
    private final com.sentient.service.AlarmService alarmService;
    private final com.sentient.service.HomeAssistantService homeAssistant;
    private final com.sentient.service.FlashcardService cards;
    private final com.sentient.service.PresenceService presence;
    private final com.sentient.agent.AgentRuntime agents;
    private Listener listener;

    // Active WebSocket clients
    private final Set<WsContext> clients = ConcurrentHashMap.newKeySet();
    /** Per-WS-session metadata: deviceName, capabilities, lastSeen. */
    private final java.util.Map<String, JsonObject> deviceMeta = new ConcurrentHashMap<>();
    /** Native helper sessions keyed by sessionId; separate from browser {@code clients}. */
    private final java.util.Map<String, WsContext> helperClients = new ConcurrentHashMap<>();
    /** Per-helper-session metadata: name, platform, capabilities. */
    private final java.util.Map<String, JsonObject> helperMeta = new ConcurrentHashMap<>();
    /** Inbound mesh-sync sessions keyed by WS session id. */
    private final java.util.Map<String, com.sentient.mesh.MeshSyncSession> meshSessions = new ConcurrentHashMap<>();
    /** One-shot listeners for VIEW_DEVICE / screen_frame round-trips, keyed by requestId. */
    private final java.util.Map<String, java.util.concurrent.CompletableFuture<String>> pendingScreenCaptures =
            new ConcurrentHashMap<>();
    private String currentSessionId = "";

    // Response control — for stop/interrupt
    /**
     * Per-turn response control. Each chat turn gets its own {@code Turn} so a
     * finishing or stopped turn can't clobber another in-flight turn's pacing or
     * threads (multiple tabs, or voice + web at once). {@link #currentTurn} points
     * at the most recent turn — the one a "stop" cancels.
     */
    private static final class Turn {
        volatile boolean active = true;
        volatile Thread streamThread;
        volatile Thread audioThread;
    }
    private volatile Turn currentTurn;

    public WebServer() {
        this.groq = new GroqService();
        this.openClaw = new OpenClawService();
        this.localLlm = new LocalLlmService();
        this.memory = new MemoryService();
        // STRETCH §6 (KG half): structured facts distilled from memory, injected
        // into the chat prompt alongside the episodic "## Relevant memories" block.
        this.kg = new com.sentient.service.KnowledgeGraphService();
        this.openClawConfig = new OpenClawConfigManager();
        hydrateOpenClawFromConfig();
        this.spotify = new SpotifyService();
        this.automation = new AutomationService();
        this.googleTasks = new GoogleTasksService();
        this.googleCalendar = new GoogleCalendarService();
        this.tailscale = new TailscaleService();
        this.auth = new AuthService();
        this.vault = new CredentialVault();
        this.setup = new SetupService(this.openClawConfig);
        // Mesh layer — Phase 1 is read-only (peer-list persistence + UI info).
        // ProfileManager owns the ReplicatedDoc that backs replicated state.
        this.mesh = new com.sentient.mesh.MeshService(
                ProfileManager.getInstance().replicatedDoc(),
                new com.sentient.mesh.PeerRegistry());
        // STRETCH §14: Conversation DAG. Per-master, never replicates.
        this.chatGraph = new com.sentient.service.ChatGraphStore();
        // STRETCH §7: event log + scheduled briefings. Per-master, never replicates.
        this.eventLog = new com.sentient.service.EventLog();
        this.briefings = new com.sentient.service.BriefingService(this::broadcast);
        // STRETCH §8: optional Home Assistant integration.
        this.homeAssistant = new com.sentient.service.HomeAssistantService();
        // STRETCH §12: spaced-repetition flashcards.
        this.cards = new com.sentient.service.FlashcardService();
        // STRETCH §7 read side: pure-statistics insights over the event log +
        // chat graph + memory/KG/cards. No LLM, per-master (never replicates).
        this.insights = new com.sentient.service.InsightService(
                this.eventLog, this.memory, this.kg, this.chatGraph, this.cards);
        // Let briefing templates embed a week-at-a-glance via {{insights}}.
        this.briefings.setInsightsSupplier(this.insights::summaryLine);
        // Working alarms: ring the profile-stored "HH:mm" alarms over WS.
        // Snapshot the live list inside the supplier so the tick thread never
        // iterates a list the mesh thread is mutating.
        this.alarmService = new com.sentient.service.AlarmService(
                () -> new java.util.ArrayList<>(
                        ProfileManager.getInstance().getUserProfile().alarms),
                this::broadcast,
                java.time.Clock.systemDefaultZone());
        // STRETCH §1: ambient room awareness (browser channel only for v1).
        this.presence = new com.sentient.service.PresenceService();
        // STRETCH §5: long-running agent runtime. Reuses the chat engines for a
        // history-free single-shot completion; pushes live progress over WS.
        this.agents = new com.sentient.agent.AgentRuntime(
                new com.sentient.agent.AgentStore(),
                this::agentComplete,
                this::resolveAgentEngine,
                rec -> {
                    JsonObject m = new JsonObject();
                    m.addProperty("type", "agent_update");
                    m.add("agent", rec.summaryJson());
                    broadcast(m);
                });
        // Park any agent left mid-flight by a previous crash/kill so it can be resumed.
        this.agents.recoverInterrupted();

        this.app = Javalin.create(config -> {
            config.staticFiles.add("/web", Location.CLASSPATH);
            config.http.defaultContentType = "application/json";
            // Wire Gson as the JSON mapper so ctx.json(...) actually works.
            // Without this, every ctx.json(<object>) call 500s on Javalin 6.
            config.jsonMapper(new io.javalin.json.JsonMapper() {
                @Override
                public String toJsonString(Object obj, java.lang.reflect.Type type) {
                    return gson.toJson(obj, type);
                }
                @Override
                public <T> T fromJsonString(String json, java.lang.reflect.Type targetType) {
                    return gson.fromJson(json, targetType);
                }
            });
        });

        setupAuthGate();
        setupWebSocket();
        setupRestEndpoints();
        initListener();
    }

    public void start() {
        app.start(PORT);
        System.out.println("[WebServer] Running at http://localhost:" + PORT);

        // Start the mesh maintenance loop: every paired peer in the registry
        // gets a periodic dial; once an outbound link is up the broadcaster
        // fans local ops out over it.
        mesh.startMaintenance();

        // Phase 4: mDNS auto-discovery. We can only build this after start()
        // because we need to know the actual listening port. mDNS init is
        // best-effort: a failure (Docker, no multicast, weird firewall) just
        // leaves discovery disabled.
        try {
            com.sentient.mesh.MeshDiscovery disc = new com.sentient.mesh.MeshDiscovery(
                    mesh.masterId(), PORT);
            mesh.setDiscovery(disc);
            disc.start();
        } catch (Exception e) {
            System.err.println("[WebServer] mDNS discovery setup failed: " + e.getMessage());
        }

        // STRETCH §7: kick the briefing scheduler.
        briefings.start();

        // Kick the alarm scheduler (daemon, 20s tick).
        alarmService.start();

        // Open browser automatically (best-effort, all three desktop OSes).
        try {
            String os = System.getProperty("os.name").toLowerCase();
            String url = "http://localhost:" + PORT;
            if (os.contains("mac")) {
                Runtime.getRuntime().exec(new String[] { "open", url });
            } else if (os.contains("win")) {
                Runtime.getRuntime().exec(new String[] { "rundll32", "url.dll,FileProtocolHandler", url });
            } else if (os.contains("linux")) {
                Runtime.getRuntime().exec(new String[] { "xdg-open", url });
            }
        } catch (Exception ignored) {
        }
    }

    public void stop() {
        if (listener != null)
            listener.stop();
        TextToSpeech.shutdown();
        if (mesh.discovery() != null) {
            try { mesh.discovery().stop(); } catch (Exception ignored) {}
        }
        mesh.stopMaintenance();
        briefings.stop();
        alarmService.stop();
        if (agents != null) agents.shutdown();
        app.stop();
    }

    // ── Auth gate (shared password) ─────────────────────

    /**
     * Routes that should always be reachable, even when auth is required.
     * These are: the login screen + auth APIs, OAuth callback returns, and the
     * static asset root (so we can deliver the login page itself).
     */
    private static final java.util.Set<String> AUTH_OPEN_PATHS = java.util.Set.of(
            "/", "/login", "/login.html", "/favicon.ico",
            "/api/auth/status", "/api/auth/login",
            "/api/spotify/callback", "/api/tasks/google/callback");

    private void setupAuthGate() {
        // Auth endpoints always exist.
        app.get("/api/auth/status", ctx -> {
            JsonObject s = auth.statusJson();
            // Tell the client whether THEIR token is still valid.
            String tok = readToken(ctx);
            s.addProperty("loggedIn", !auth.isAuthRequired() || auth.isValidToken(tok));
            ctx.result(s.toString());
            ctx.contentType("application/json");
        });

        app.post("/api/auth/login", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String password = getStr(body, "password", "");
            if (!auth.checkPassword(password)) {
                ctx.status(401).result("{\"error\":\"Invalid password.\"}");
                ctx.contentType("application/json");
                return;
            }
            JsonObject out = new JsonObject();
            out.addProperty("success", true);
            // If no password is set, no token is needed; return a dummy so the client
            // can still store a flag in localStorage.
            out.addProperty("token", auth.isAuthRequired() ? auth.issueToken() : "OPEN");
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });

        app.post("/api/auth/logout", ctx -> {
            auth.revokeToken(readToken(ctx));
            ctx.result("{\"success\":true}");
            ctx.contentType("application/json");
        });

        app.post("/api/auth/password", ctx -> {
            // Setting the first password is open (no prior token). Changing requires a valid token.
            if (auth.isAuthRequired() && !auth.isValidToken(readToken(ctx))) {
                ctx.status(401).result("{\"error\":\"Log in first.\"}");
                return;
            }
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String pw = getStr(body, "password", "");
            // Changing an existing password requires proving knowledge of the current
            // one — a stolen/borrowed device token alone must not be able to rotate the
            // master password and lock everyone else out.
            if (auth.isPasswordSet() && !auth.checkPassword(getStr(body, "currentPassword", ""))) {
                ctx.status(401).result("{\"error\":\"Current password is incorrect.\"}");
                return;
            }
            auth.setPassword(pw);
            JsonObject out = new JsonObject();
            out.addProperty("success", true);
            out.addProperty("required", auth.isAuthRequired());
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });

        // Filter: every /api/* request goes through the gate.
        app.before("/api/*", ctx -> {
            if (!auth.isAuthRequired()) return;
            String path = ctx.path();
            if (AUTH_OPEN_PATHS.contains(path)) return;
            String tok = readToken(ctx);
            if (!auth.isValidToken(tok)) {
                ctx.status(401).result("{\"error\":\"Authentication required.\"}");
                ctx.contentType("application/json");
                ctx.skipRemainingHandlers();
            }
        });

        // Standalone login page (served regardless of static-file path).
        app.get("/login", ctx -> {
            ctx.contentType("text/html; charset=UTF-8");
            ctx.result(LOGIN_PAGE_HTML);
        });
    }

    private static String readToken(io.javalin.http.Context ctx) {
        String t = ctx.header("X-Sentient-Token");
        if (t == null || t.isEmpty()) t = ctx.queryParam("token");
        return t == null ? "" : t;
    }

    // Inline login page — small, no framework, no external assets.
    private static final String LOGIN_PAGE_HTML =
            "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Sentient · Sign in</title>"
            + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
            + "<style>"
            + "body{background:#0d0d0d;color:#e5e7eb;font-family:ui-monospace,Menlo,monospace;"
            + "display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0}"
            + ".box{background:#1a1a1a;padding:32px;border:1px solid #27272a;border-radius:12px;width:340px}"
            + "h1{margin:0 0 16px;font-size:18px;letter-spacing:1px;color:#a3e635}"
            + "input{width:100%;box-sizing:border-box;padding:10px;background:#0d0d0d;color:#e5e7eb;"
            + "border:1px solid #3f3f46;border-radius:6px;font:inherit;font-size:14px;margin-bottom:12px}"
            + "button{width:100%;padding:10px;background:#a3e635;color:#0d0d0d;border:0;border-radius:6px;"
            + "font:inherit;font-weight:600;cursor:pointer}"
            + ".err{color:#f87171;margin-top:8px;min-height:1em;font-size:13px}"
            + ".hint{color:#71717a;font-size:12px;margin-top:14px;line-height:1.5}"
            + "</style></head><body><div class=\"box\">"
            + "<h1>SENTIENT · SIGN IN</h1>"
            + "<form id=\"f\"><input id=\"pw\" type=\"password\" placeholder=\"password\" autofocus>"
            + "<button type=\"submit\">SIGN IN</button></form>"
            + "<div class=\"err\" id=\"err\"></div>"
            + "<div class=\"hint\">If you haven't set a password yet, leave the field empty and click "
            + "Sign In. Then set one from Settings → Device Login.</div>"
            + "<script>"
            + "document.getElementById('f').addEventListener('submit',async e=>{e.preventDefault();"
            + "const r=await fetch('/api/auth/login',{method:'POST',headers:{'Content-Type':'application/json'},"
            + "body:JSON.stringify({password:document.getElementById('pw').value})});"
            + "if(!r.ok){document.getElementById('err').textContent='Incorrect password.';return;}"
            + "const d=await r.json();localStorage.setItem('sentient_token',d.token);location.href='/';});"
            + "</script></div></body></html>";

    // ── WebSocket ───────────────────────────────────────

    private void setupWebSocket() {
        app.ws("/ws", ws -> {
            ws.onConnect(ctx -> {
                if (auth.isAuthRequired()) {
                    String tok = ctx.queryParam("token");
                    if (tok == null) tok = ctx.header("X-Sentient-Token");
                    if (!auth.isValidToken(tok)) {
                        System.out.println("[WS] Rejecting unauthenticated connect.");
                        try { ctx.closeSession(); } catch (Exception ignored) {}
                        return;
                    }
                }
                clients.add(ctx);
                System.out.println("[WS] Client connected: " + ctx.sessionId());
                // Phase 3 failover seed: tell the browser about us + every
                // paired peer so it can fall back when this master goes down.
                try {
                    JsonObject meshHello = new JsonObject();
                    meshHello.addProperty("type", "mesh_peers");
                    meshHello.addProperty("self", mesh.masterId());
                    JsonArray peers = new JsonArray();
                    // Always include self as the first peer so the browser has a
                    // canonical record of who it's bound to.
                    JsonObject selfPeer = new JsonObject();
                    selfPeer.addProperty("masterId", mesh.masterId());
                    selfPeer.addProperty("url", "");
                    selfPeer.addProperty("isSelf", true);
                    peers.add(selfPeer);
                    for (com.sentient.mesh.PeerRegistry.Peer p : mesh.registry().sortedByMasterId()) {
                        JsonObject pj = p.toPublicJson();
                        pj.addProperty("isSelf", false);
                        peers.add(pj);
                    }
                    meshHello.add("peers", peers);
                    ctx.send(meshHello.toString());
                } catch (Exception e) {
                    System.err.println("[WS] Failed to send mesh_peers hello: " + e.getMessage());
                }
            });

            ws.onClose(ctx -> {
                clients.remove(ctx);
                deviceMeta.remove(ctx.sessionId());
                presence.onDeviceDisconnected(ctx.sessionId());
                System.out.println("[WS] Client disconnected: " + ctx.sessionId());
            });

            ws.onMessage(ctx -> {
                JsonObject msg = gson.fromJson(ctx.message(), JsonObject.class);
                String type = msg.has("type") ? msg.get("type").getAsString() : "";

                switch (type) {
                    case "chat":
                        String text = msg.get("text").getAsString();
                        boolean isWeb = msg.has("source") && "web".equals(msg.get("source").getAsString());
                        String modelOverride = msg.has("modelOverride") ? msg.get("modelOverride").getAsString() : "AUTO";
                        String imageBase64 = msg.has("image") ? msg.get("image").getAsString() : null;
                        String fileName = msg.has("fileName") ? msg.get("fileName").getAsString() : null;
                        String fileType = msg.has("fileType") ? msg.get("fileType").getAsString() : null;
                        String engine = msg.has("engine") ? msg.get("engine").getAsString() : "groq";
                        handleChat(text, !isWeb, modelOverride, imageBase64, fileName, fileType, engine, ctx.sessionId());
                        break;
                    case "record":
                        if (listener != null)
                            listener.startListening();
                        break;
                    case "set_listener":
                        // Browser controls when the server-side wake-word listener is active.
                        // Sent on tab change: VOICE tab → paused=false, every other tab → paused=true.
                        boolean wantPaused = !msg.has("paused") || msg.get("paused").getAsBoolean();
                        if (listener != null) listener.setPaused(wantPaused);
                        break;
                    case "stop":
                        stopResponse();
                        break;
                    case "init":
                        String sid = msg.has("sessionId") ? msg.get("sessionId").getAsString() : "";
                        if (!sid.equals(currentSessionId)) {
                            // Conversation history is shared (single-user design). Only reset it
                            // when this is the sole connected client — a genuine fresh session /
                            // reconnect. A second concurrent tab must NOT wipe the first tab's
                            // in-flight conversation. (Full per-session history is a future item.)
                            boolean soleClient = clients.size() <= 1;
                            currentSessionId = sid;
                            if (soleClient) {
                                groq.extractSessionProfile();
                                groq.clearHistory();
                            }

                            String username = ProfileManager.getInstance().getUserProfile().username;
                            JsonObject welcome = new JsonObject();
                            welcome.addProperty("type", "system");
                            welcome.addProperty("text", "Welcome back, " + username);
                            ctx.send(welcome.toString());
                        }
                        break;
                    case "ping":
                        // Keep-alive from web client handled silently
                        break;
                    case "register_device": {
                        // Browser announces this device's display name + capabilities.
                        JsonObject meta = new JsonObject();
                        meta.addProperty("sessionId", ctx.sessionId());
                        meta.addProperty("name", msg.has("name") ? msg.get("name").getAsString() : "Device");
                        meta.addProperty("platform", msg.has("platform") ? msg.get("platform").getAsString() : "");
                        if (msg.has("capabilities")) meta.add("capabilities", msg.get("capabilities"));
                        // STRETCH §1: pick up room / owner hints if the browser
                        // sent them (saved in localStorage on previous SET_ROOM calls).
                        String room = msg.has("room") ? msg.get("room").getAsString() : "";
                        String owner = msg.has("owner") ? msg.get("owner").getAsString() : "";
                        if (!room.isEmpty()) meta.addProperty("room", room);
                        if (!owner.isEmpty()) meta.addProperty("owner", owner);
                        meta.addProperty("lastSeen", System.currentTimeMillis());
                        deviceMeta.put(ctx.sessionId(), meta);
                        presence.onDeviceConnected(ctx.sessionId(),
                                owner.isEmpty()
                                        ? (meta.has("name") ? meta.get("name").getAsString() : "guest")
                                        : owner,
                                room);
                        // Broadcast device list update so every tab sees the new device
                        broadcastDeviceList();
                        break;
                    }
                    case "request_screen": {
                        // Forward a screen-frame request to the target device by sessionId.
                        String target = msg.has("targetSessionId") ? msg.get("targetSessionId").getAsString() : "";
                        String reqId = msg.has("requestId") ? msg.get("requestId").getAsString() : "";
                        JsonObject fwd = new JsonObject();
                        fwd.addProperty("type", "capture_screen");
                        fwd.addProperty("requestId", reqId);
                        fwd.addProperty("requesterSessionId", ctx.sessionId());
                        sendToSession(target, fwd);
                        break;
                    }
                    case "screen_frame": {
                        // Device replies with a captured frame — relay back to requester.
                        String requester = msg.has("requesterSessionId")
                                ? msg.get("requesterSessionId").getAsString() : "";
                        if (!requester.isEmpty()) sendToSession(requester, msg);

                        // VIEW_DEVICE round-trip: resolve any pending future waiting on this requestId.
                        String reqId = msg.has("requestId") && !msg.get("requestId").isJsonNull()
                                ? msg.get("requestId").getAsString() : null;
                        if (reqId != null) {
                            java.util.concurrent.CompletableFuture<String> pending =
                                    pendingScreenCaptures.remove(reqId);
                            if (pending != null) {
                                String frame = msg.has("frame") && !msg.get("frame").isJsonNull()
                                        ? msg.get("frame").getAsString() : "";
                                if (frame.isEmpty() || !(msg.has("ok") && msg.get("ok").getAsBoolean())) {
                                    pending.completeExceptionally(
                                            new java.util.concurrent.CancellationException(
                                                    "Device returned no frame (capture denied or failed)."));
                                } else {
                                    pending.complete(frame);
                                }
                            }
                        }
                        break;
                    }
                    case "remote_action": {
                        // Relay a control request to the target device.
                        // Browsers can act on `OPEN_URL` and `SWITCH_PANEL`. The native helper
                        // additionally handles `TYPE_TEXT`, `CLICK_AT`, `LAUNCH_APP`, `KEY_COMBO`.
                        // See DEVICE_CONTROL.md.
                        String target = msg.has("targetSessionId") ? msg.get("targetSessionId").getAsString() : "";
                        JsonObject fwd = new JsonObject();
                        fwd.addProperty("type", "remote_action");
                        if (msg.has("action")) fwd.add("action", msg.get("action"));
                        // Forward the well-known per-action fields verbatim.
                        for (String k : new String[]{"url", "panel", "text", "bundleId", "keys", "x", "y", "payload"}) {
                            if (msg.has(k)) fwd.add(k, msg.get(k));
                        }
                        String fromDevice = msg.has("fromDevice") ? msg.get("fromDevice").getAsString() : "";
                        if (fromDevice.isEmpty()) {
                            JsonObject meta = deviceMeta.get(ctx.sessionId());
                            fromDevice = meta != null && meta.has("name") ? meta.get("name").getAsString() : "another device";
                        }
                        fwd.addProperty("fromDevice", fromDevice);
                        fwd.addProperty("requesterSessionId", ctx.sessionId());
                        if (helperClients.containsKey(target)) {
                            forwardToHelper(target, fwd);
                        } else {
                            sendToSession(target, fwd);
                        }
                        break;
                    }
                    case "webrtc_offer":
                    case "webrtc_answer":
                    case "ice_candidate": {
                        // Pure signalling relay — server has no view of the SDP, just shuttles it.
                        String targetId = msg.has("targetSessionId") && !msg.get("targetSessionId").isJsonNull()
                                ? msg.get("targetSessionId").getAsString() : "";
                        if (targetId.isEmpty()) break;
                        sendToSession(targetId, msg);
                        break;
                    }
                    default:
                        System.out.println("[WS] Unknown message type: " + type);
                }
            });
        });

        // Native OS helper WS endpoint — only the per-device helper CLI connects here.
        // Kept separate from /ws so helpers aren't included in browser broadcasts.
        app.ws("/helper", ws -> {
            ws.onConnect(ctx -> {
                if (auth.isAuthRequired()) {
                    String tok = ctx.queryParam("token");
                    if (tok == null) tok = ctx.header("X-Sentient-Token");
                    if (!auth.isValidToken(tok)) {
                        System.out.println("[Helper] Rejecting unauthenticated connect.");
                        try { ctx.closeSession(); } catch (Exception ignored) {}
                        return;
                    }
                }
                helperClients.put(ctx.sessionId(), ctx);
                System.out.println("[Helper] connected: " + ctx.sessionId());
            });
            ws.onClose(ctx -> {
                helperClients.remove(ctx.sessionId());
                helperMeta.remove(ctx.sessionId());
                System.out.println("[Helper] disconnected: " + ctx.sessionId());
            });
            ws.onMessage(ctx -> {
                try {
                    JsonObject msg = gson.fromJson(ctx.message(), JsonObject.class);
                    String type = msg.has("type") ? msg.get("type").getAsString() : "";
                    switch (type) {
                        case "register_helper": {
                            JsonObject meta = new JsonObject();
                            meta.addProperty("sessionId", ctx.sessionId());
                            meta.addProperty("name", msg.has("name") ? msg.get("name").getAsString() : "Helper");
                            meta.addProperty("platform", msg.has("platform") ? msg.get("platform").getAsString() : "");
                            if (msg.has("capabilities")) meta.add("capabilities", msg.get("capabilities"));
                            meta.addProperty("lastSeen", System.currentTimeMillis());
                            meta.addProperty("kind", "helper");
                            helperMeta.put(ctx.sessionId(), meta);
                            break;
                        }
                        case "action_result": {
                            // Helper reports back: status of a remote action it executed.
                            String action = msg.has("action") ? msg.get("action").getAsString() : "?";
                            boolean ok = msg.has("success") && msg.get("success").getAsBoolean();
                            System.out.println("[Helper] " + action + " → " + (ok ? "ok" : "fail"));
                            break;
                        }
                        default:
                            System.out.println("[Helper] message: " + ctx.message());
                    }
                } catch (Exception e) {
                    System.err.println("[Helper] message parse error: " + e.getMessage());
                }
            });
        });

        // ── Mesh-sync WS (STRETCH §9, Phase 2) ─────────────────
        // Master-to-master only — never speaks to browsers. Authentication is
        // HMAC-based via the per-peer key stored in PeerRegistry; no shared
        // password gate here because the HMAC itself is the access control.
        app.ws("/mesh-sync", ws -> {
            ws.onConnect(ctx -> {
                com.sentient.mesh.MeshSyncSession sess = new com.sentient.mesh.MeshSyncSession(
                        mesh,
                        out -> {
                            try { ctx.send(out.toString()); }
                            catch (Exception ignored) {}
                        });
                meshSessions.put(ctx.sessionId(), sess);
                System.out.println("[mesh-sync] inbound connected: " + ctx.sessionId());
            });
            ws.onClose(ctx -> {
                com.sentient.mesh.MeshSyncSession sess = meshSessions.remove(ctx.sessionId());
                if (sess != null) sess.close();
                System.out.println("[mesh-sync] inbound closed: " + ctx.sessionId());
            });
            ws.onMessage(ctx -> {
                com.sentient.mesh.MeshSyncSession sess = meshSessions.get(ctx.sessionId());
                if (sess == null) return;
                try {
                    JsonObject m = gson.fromJson(ctx.message(), JsonObject.class);
                    sess.onMessage(m);
                } catch (Exception e) {
                    System.err.println("[mesh-sync] parse error: " + e.getMessage());
                }
            });
        });
    }

    /**
     * Find a connected browser device's WS session id by display name (case-insensitive).
     * Returns null when no browser device with that name is currently connected.
     */
    private String lookupDeviceSession(String name) {
        return lookupByName(deviceMeta, name);
    }

    /**
     * Find a connected native helper's WS session id by display name (case-insensitive).
     * Returns null when no helper with that name is currently connected.
     */
    private String lookupHelperSession(String name) {
        return lookupByName(helperMeta, name);
    }

    /** Shared by {@link #lookupDeviceSession}/{@link #lookupHelperSession}: case-insensitive name → session id. */
    private static String lookupByName(java.util.Map<String, JsonObject> meta, String name) {
        if (name == null) return null;
        String want = name.trim();
        if (want.isEmpty()) return null;
        for (java.util.Map.Entry<String, JsonObject> e : meta.entrySet()) {
            JsonObject m = e.getValue();
            String n = m != null && m.has("name") ? m.get("name").getAsString() : "";
            if (want.equalsIgnoreCase(n)) return e.getKey();
        }
        return null;
    }

    /** Send a message to a single native helper WS session. */
    private void forwardToHelper(String sessionId, JsonObject msg) {
        WsContext ctx = helperClients.get(sessionId);
        if (ctx == null) return;
        try { ctx.send(msg.toString()); } catch (Exception ignored) {}
    }

    private void sendToSession(String sessionId, JsonObject msg) {
        if (sessionId == null || sessionId.isEmpty()) return;
        String json = msg.toString();
        for (WsContext c : clients) {
            if (sessionId.equals(c.sessionId())) {
                try { c.send(json); } catch (Exception ignored) {}
                return;
            }
        }
    }

    /** True when a browser WS session with this id is currently connected. */
    private boolean isSessionConnected(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) return false;
        for (WsContext c : clients) {
            if (sessionId.equals(c.sessionId())) return true;
        }
        return false;
    }

    // ── Setup-wizard progress streaming ─────────────────

    private String startSetupJob(String phase) {
        String id = phase + "-" + System.currentTimeMillis();
        JsonObject msg = new JsonObject();
        msg.addProperty("type", "setup_progress");
        msg.addProperty("jobId", id);
        msg.addProperty("phase", phase);
        msg.addProperty("level", "info");
        msg.addProperty("line", "Starting…");
        broadcast(msg);
        return id;
    }

    /**
     * Build a {@link SetupService.ProgressSink} that forwards every line over
     * the existing WS broadcast as a {@code setup_progress} message.
     */
    private SetupService.ProgressSink setupProgressSink(String jobId) {
        return new SetupService.ProgressSink() {
            @Override
            public void emit(String phase, String level, String line) {
                JsonObject msg = new JsonObject();
                msg.addProperty("type", "setup_progress");
                msg.addProperty("jobId", jobId);
                msg.addProperty("phase", phase);
                msg.addProperty("level", level);
                msg.addProperty("line", line);
                broadcast(msg);
            }
            @Override
            public void done(String phase, boolean success, String summary) {
                JsonObject msg = new JsonObject();
                msg.addProperty("type", "setup_progress");
                msg.addProperty("jobId", jobId);
                msg.addProperty("phase", phase);
                msg.addProperty("level", success ? "ok" : "err");
                msg.addProperty("done", true);
                msg.addProperty("success", success);
                msg.addProperty("line", summary);
                broadcast(msg);
            }
        };
    }

    private void broadcastVaultUpdated() {
        JsonObject msg = new JsonObject();
        msg.addProperty("type", "vault_updated");
        broadcast(msg);
    }

    /** Snapshot of the profile's alarms as {@code {alarms:["HH:mm",…]}}. */
    private static JsonObject alarmsJson() {
        JsonObject out = new JsonObject();
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        for (String a : new java.util.ArrayList<>(
                ProfileManager.getInstance().getUserProfile().alarms)) {
            arr.add(a);
        }
        out.add("alarms", arr);
        return out;
    }

    /** Broadcast a {@code {type:"command", action, param}} message to every client. */
    private void broadcastCommand(String action, String param) {
        JsonObject cmdMsg = new JsonObject();
        cmdMsg.addProperty("type", "command");
        cmdMsg.addProperty("action", action);
        if (param != null) cmdMsg.addProperty("param", param);
        broadcast(cmdMsg);
    }

    private void broadcastDeviceList() {
        JsonObject msg = new JsonObject();
        msg.addProperty("type", "device_list");
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        for (JsonObject m : deviceMeta.values()) arr.add(m);
        msg.add("devices", arr);
        broadcast(msg);
    }

    // ── Chat Handler ────────────────────────────────────

    private void handleChat(String text) {
        handleChat(text, true, "AUTO", null, null, null, "groq", null);
    }

    private void handleChat(String text, boolean playOnServer, String modelOverride, String imageBase64, String fileName, String fileType, String engine) {
        handleChat(text, playOnServer, modelOverride, imageBase64, fileName, fileType, engine, null);
    }

    /**
     * @param requesterSessionId WS session id of the device that issued this turn
     *        (null for voice/internal turns). Used to target a secret autofill at the
     *        requesting device instead of broadcasting the password to every client.
     */
    private void handleChat(String text, boolean playOnServer, String modelOverride, String imageBase64, String fileName, String fileType, String engine, String requesterSessionId) {
        // Pick the engine. "auto" walks the configured chain (OpenClaw → Groq → Local)
        // with each hop's own reachability check. The explicit engines fall back to
        // Groq if they're unreachable, so a stale dropdown setting still gets a reply.
        java.util.concurrent.CompletableFuture<String> future;
        String chosen = engine == null ? "groq" : engine.toLowerCase();

        if ("auto".equals(chosen)) {
            chosen = pickAutoEngine();
            if (!"groq".equals(chosen)) {
                JsonObject info = new JsonObject();
                info.addProperty("type", "system");
                info.addProperty("text", "auto → " + chosen);
                broadcast(info);
            }
        }

        // Build the memory hint for this turn — top-k relevant past memories,
        // formatted as a markdown block ready to drop into a system prompt.
        // Empty when nothing scores high enough, so injection is a no-op.
        String memoryBlock = memory.buildPromptBlock(text, 5);

        // STRETCH §1: prepend a one-line ambient presence summary so the LLM
        // knows who's home + where they are when answering "is anyone in the
        // office?", "ask Maya about dinner", etc.
        String presenceLine = presence.systemPromptLine();
        if (!presenceLine.isEmpty()) {
            memoryBlock = (memoryBlock == null ? "" : memoryBlock)
                    + (memoryBlock != null && !memoryBlock.isEmpty() ? "\n\n" : "")
                    + "## Presence\n" + presenceLine;
        }

        // STRETCH §6 (KG half): append structured "## Known facts" relevant to this
        // turn. Empty when nothing overlaps, so it's a no-op cost-wise.
        String kgBlock = kg.buildPromptBlock(text, 6);
        if (!kgBlock.isEmpty()) {
            memoryBlock = (memoryBlock == null ? "" : memoryBlock)
                    + (memoryBlock != null && !memoryBlock.isEmpty() ? "\n\n" : "")
                    + kgBlock;
        }

        if ("local".equals(chosen)) {
            if (localLlm.isUp()) {
                future = localLlm.processCommand(text, modelOverride, imageBase64, fileName, fileType, memoryBlock);
            } else {
                System.err.println("[WebServer] Local LLM selected but server unreachable — falling back to Groq.");
                JsonObject warn = new JsonObject();
                warn.addProperty("type", "system");
                warn.addProperty("text", "Local LLM is offline — using Groq for this turn.");
                broadcast(warn);
                future = groq.processCommand(text, modelOverride, imageBase64, fileName, fileType, memoryBlock);
            }
        } else if ("openclaw".equals(chosen)) {
            if (openClaw.isGatewayUp()) {
                future = openClaw.processCommand(text, modelOverride, imageBase64, fileName, fileType, memoryBlock);
            } else {
                System.err.println("[WebServer] OpenClaw selected but gateway unreachable — falling back to Groq.");
                JsonObject warn = new JsonObject();
                warn.addProperty("type", "system");
                warn.addProperty("text", "OpenClaw gateway is offline — using Groq for this turn.");
                broadcast(warn);
                future = groq.processCommand(text, modelOverride, imageBase64, fileName, fileType, memoryBlock);
            }
        } else {
            future = groq.processCommand(text, modelOverride, imageBase64, fileName, fileType, memoryBlock);
        }
        // Capture the user's message as a memory before we hear back. Even if the LLM
        // call fails, we still want the user side recorded — that's the part that
        // matters for "remember what I said an hour ago".
        final String engineLabel = chosen;
        memory.remember("chat", "user", text, "engine:" + engineLabel);

        // STRETCH §14: append the user turn to the chat DAG so future "branch
        // from here" / "audit" actions have a stable handle.
        java.util.List<String> attachments = new java.util.ArrayList<>();
        if (fileName != null && !fileName.isEmpty()) attachments.add(fileName);
        if (imageBase64 != null && !imageBase64.isEmpty()) attachments.add("image");
        final String userNodeId = chatGraph.append(currentSessionId.isEmpty() ? "default" : currentSessionId,
                "user", text, null, null, attachments, null);

        future.thenAccept(response -> {
            List<String[]> commands = extractCommands(response);
            // Strip command tags but PRESERVE newlines/indentation. The frontend renders
            // this through marked.parse(), so the old `\\s{2,}` -> " " collapse flattened
            // every list, fenced code block, and paragraph into one run-on line. HTML
            // already collapses interior spaces on its own, so trimming is enough.
            String cleanResponse = CMD_PATTERN.matcher(response).replaceAll("").trim();

            // Capture the assistant turn too, so retrieval can surface both sides.
            if (!cleanResponse.isEmpty()) {
                memory.remember("chat", "assistant", cleanResponse, "engine:" + engineLabel);
            }

            // STRETCH §14: append the assistant turn to the chat DAG.
            if (!cleanResponse.isEmpty()) {
                java.util.List<String> toolNames = new java.util.ArrayList<>();
                for (String[] c : commands) toolNames.add(c[0]);
                chatGraph.append(currentSessionId.isEmpty() ? "default" : currentSessionId,
                        "assistant", cleanResponse, engineLabel, toolNames, null, userNodeId);
            }

            // Check if AI wants to continue conversation
            boolean shouldContinue = commands.stream()
                    .anyMatch(cmd -> "CONTINUE_CONVERSATION".equals(cmd[0]));

            // Send commands to frontend (handle server-side commands first)
            for (String[] cmd : commands) {
                if ("CONTINUE_CONVERSATION".equals(cmd[0]))
                    continue;

                // Handle CREATE_PLAYLIST server-side
                if ("CREATE_PLAYLIST".equals(cmd[0]) && cmd[1] != null) {
                    String playlistName = cmd[1].trim();
                    JsonObject playlist = spotify.createPlaylist(playlistName, "", false);
                    JsonObject cmdMsg = new JsonObject();
                    cmdMsg.addProperty("type", "command");
                    cmdMsg.addProperty("action", "CREATE_PLAYLIST");
                    if (playlist != null && playlist.has("id")) {
                        cmdMsg.addProperty("param", playlist.get("id").getAsString());
                        cmdMsg.addProperty("name", playlistName);
                    } else if (playlist != null && playlist.has("error")) {
                        cmdMsg.addProperty("error", playlist.get("error").getAsString());
                    }
                    broadcast(cmdMsg);
                    continue;
                }

                // Handle ADD_EVENT server-side — create calendar event
                if ("ADD_EVENT".equals(cmd[0]) && cmd[1] != null) {
                    String[] eventParts = cmd[1].split("\\|", 4);
                    String evTitle = eventParts.length > 0 ? eventParts[0].trim() : "Untitled";
                    String evDesc = eventParts.length > 1 ? eventParts[1].trim() : "";
                    String evStart = eventParts.length > 2 ? eventParts[2].trim() : "";
                    String evEnd = eventParts.length > 3 ? eventParts[3].trim() : evStart;

                    // Append local timezone offset if missing (AI sends 2026-03-25T10:00 without
                    // offset)
                    evStart = ensureTimezoneOffset(evStart);
                    evEnd = ensureTimezoneOffset(evEnd);

                    if (googleCalendar.isAuthenticated()) {
                        try {
                            googleCalendar.createEvent(evTitle, evDesc, evStart, evEnd).get();
                        } catch (Exception e) {
                            System.err.println("[WebServer] Failed to create Google event: " + e.getMessage());
                        }
                    } else {
                        // Save locally
                        ProfileManager.EventItem event = new ProfileManager.EventItem();
                        event.title = evTitle;
                        event.description = evDesc;
                        event.start = evStart;
                        event.end = evEnd;
                        event.allDay = evStart.length() <= 10;
                        ProfileManager.getInstance().addEvent(event);
                    }

                    JsonObject cmdMsg = new JsonObject();
                    cmdMsg.addProperty("type", "command");
                    cmdMsg.addProperty("action", "ADD_EVENT");
                    cmdMsg.addProperty("param", evTitle);
                    broadcast(cmdMsg);
                    continue;
                }

                // STRETCH §1: SET_ROOM tags the speaker's session with a room.
                if ("SET_ROOM".equals(cmd[0]) && cmd[1] != null) {
                    String room = cmd[1].trim();
                    String sid = currentSessionId == null || currentSessionId.isEmpty()
                            ? "default" : currentSessionId;
                    presence.setRoomForDevice(sid, room);
                    JsonObject cmdMsg = new JsonObject();
                    cmdMsg.addProperty("type", "command");
                    cmdMsg.addProperty("action", "SET_ROOM");
                    cmdMsg.addProperty("param", room);
                    cmdMsg.addProperty("success", true);
                    broadcast(cmdMsg);
                    continue;
                }

                // STRETCH §1: WHO_IS_HERE returns the current presence snapshot.
                if ("WHO_IS_HERE".equals(cmd[0])) {
                    String room = cmd[1] == null ? "" : cmd[1].trim();
                    JsonObject cmdMsg = new JsonObject();
                    cmdMsg.addProperty("type", "command");
                    cmdMsg.addProperty("action", "WHO_IS_HERE");
                    cmdMsg.addProperty("param", room);
                    JsonArray arr = new JsonArray();
                    if (room.isEmpty()) {
                        for (com.sentient.service.PresenceService.PresenceRecord r : presence.snapshot()) arr.add(r.toJson());
                    } else {
                        for (com.sentient.service.PresenceService.PresenceRecord r : presence.whoIsInRoom(room)) arr.add(r.toJson());
                    }
                    cmdMsg.add("records", arr);
                    broadcast(cmdMsg);
                    continue;
                }

                // Handle DEVICE server-side (STRETCH §8 — Home Assistant)
                // Tag shape: [CMD:DEVICE:<entity_id>:<action>:<arg>]
                // The 4-piece "arg" is optional (e.g. brightness for dim).
                if ("DEVICE".equals(cmd[0]) && cmd[1] != null) {
                    String[] parts = cmd[1].split(":", 4);
                    String entityId = parts.length > 0 ? parts[0].trim() : "";
                    String action = parts.length > 1 ? parts[1].trim() : "turn_on";
                    String arg = parts.length > 2 ? parts[2].trim() : "";
                    JsonObject args = new JsonObject();
                    if (!arg.isEmpty()) {
                        // Try numeric first (brightness 0-100, temperature, etc.)
                        try {
                            args.addProperty("brightness_pct", Integer.parseInt(arg));
                        } catch (NumberFormatException nfe) {
                            args.addProperty("value", arg);
                        }
                    }
                    JsonObject cmdMsg = new JsonObject();
                    cmdMsg.addProperty("type", "command");
                    cmdMsg.addProperty("action", "DEVICE");
                    cmdMsg.addProperty("param", entityId + " · " + action);
                    if (!homeAssistant.isConfigured()) {
                        cmdMsg.addProperty("success", false);
                        cmdMsg.addProperty("message", "Home Assistant not configured.");
                        broadcast(cmdMsg);
                        continue;
                    }
                    try {
                        JsonObject result = homeAssistant.callService(entityId, action, args);
                        cmdMsg.addProperty("success", result.has("success") && result.get("success").getAsBoolean());
                        if (result.has("error")) cmdMsg.addProperty("message", result.get("error").getAsString());
                    } catch (Exception e) {
                        cmdMsg.addProperty("success", false);
                        cmdMsg.addProperty("message", e.getMessage() == null ? "error" : e.getMessage());
                    }
                    broadcast(cmdMsg);
                    continue;
                }

                // Handle AUTOMATE server-side — fire-and-forget
                if ("AUTOMATE".equals(cmd[0]) && cmd[1] != null) {
                    String automationName = cmd[1].trim();
                    automation.trigger(automationName, null).thenAccept(result -> {
                        JsonObject cmdMsg = new JsonObject();
                        cmdMsg.addProperty("type", "command");
                        cmdMsg.addProperty("action", "AUTOMATE");
                        cmdMsg.addProperty("param", automationName);
                        cmdMsg.addProperty("success", result.has("success") && result.get("success").getAsBoolean());
                        if (result.has("message"))
                            cmdMsg.addProperty("message", result.get("message").getAsString());
                        broadcast(cmdMsg);
                    });
                    continue;
                }

                // Handle ADD_TASK server-side — actually create the task + push to Google
                if ("ADD_TASK".equals(cmd[0]) && cmd[1] != null) {
                    String[] taskParts = cmd[1].split("\\|", 3);
                    String taskTitle = taskParts.length > 0 ? taskParts[0].trim() : "";
                    String taskDesc = taskParts.length > 1 ? taskParts[1].trim() : "";
                    String taskDate = taskParts.length > 2 ? taskParts[2].trim() : "";
                    if (!taskTitle.isEmpty()) {
                        ProfileManager.getInstance().addTask(taskTitle, taskDesc, taskDate);
                        ProfileManager.TaskItem added = ProfileManager.getInstance().findTaskAnywhere(taskTitle);
                        if (added != null) {
                            String listName = ProfileManager.getInstance().listNameForTask(added);
                            if (listName != null) pushTaskToGoogle(listName, added);
                        }
                    }
                    JsonObject cmdMsg = new JsonObject();
                    cmdMsg.addProperty("type", "command");
                    cmdMsg.addProperty("action", "ADD_TASK");
                    cmdMsg.addProperty("param", taskTitle);
                    broadcast(cmdMsg);
                    continue;
                }

                // Handle REMOVE_TASK server-side — actually remove the task + delete on Google
                if ("REMOVE_TASK".equals(cmd[0]) && cmd[1] != null) {
                    String taskTitle = cmd[1].trim();
                    ProfileManager.TaskItem before = ProfileManager.getInstance().findTaskAnywhere(taskTitle);
                    if (before != null) {
                        String listName = ProfileManager.getInstance().listNameForTask(before);
                        if (listName != null) deleteTaskOnGoogle(listName, before);
                    }
                    ProfileManager.getInstance().removeTask(taskTitle);
                    JsonObject cmdMsg = new JsonObject();
                    cmdMsg.addProperty("type", "command");
                    cmdMsg.addProperty("action", "REMOVE_TASK");
                    cmdMsg.addProperty("param", taskTitle);
                    broadcast(cmdMsg);
                    continue;
                }

                // Handle ADD_COMMITMENT server-side
                if ("ADD_COMMITMENT".equals(cmd[0]) && cmd[1] != null) {
                    String commitText = cmd[1].trim();
                    ProfileManager.getInstance().addCommitment(commitText);
                    JsonObject cmdMsg = new JsonObject();
                    cmdMsg.addProperty("type", "command");
                    cmdMsg.addProperty("action", "ADD_COMMITMENT");
                    cmdMsg.addProperty("param", commitText);
                    broadcast(cmdMsg);
                    continue;
                }

                // Profile mutations — persist facts the user tells the assistant about
                // themselves. All advertised in Prompts; previously these tags silently
                // no-opped because the live chat path had no handler (only the now-deleted
                // DashboardView did). Mirrors the ADD_COMMITMENT handler above.
                if ("SET_USERNAME".equals(cmd[0]) && cmd[1] != null && !cmd[1].isBlank()) {
                    String name = cmd[1].trim();
                    ProfileManager.getInstance().setUsername(name);
                    broadcastCommand("SET_USERNAME", name);
                    continue;
                }
                if ("SET_RESTRICTION".equals(cmd[0]) && cmd[1] != null) {
                    boolean on = cmd[1].trim().equalsIgnoreCase("ON")
                            || cmd[1].trim().equalsIgnoreCase("TRUE");
                    ProfileManager.getInstance().setRestrictionMode(on);
                    broadcastCommand("SET_RESTRICTION", on ? "ON" : "OFF");
                    continue;
                }
                if (cmd[1] != null && !cmd[1].isBlank()) {
                    ProfileManager pm = ProfileManager.getInstance();
                    String pv = cmd[1].trim();
                    boolean profileHandled = true;
                    switch (cmd[0]) {
                        case "ADD_HABIT":      pm.addHabit(pv);      break;
                        case "ADD_PREFERENCE": pm.addPreference(pv); break;
                        case "ADD_DISLIKE":    pm.addDislike(pv);    break;
                        case "ADD_GOAL":       pm.addGoal(pv);       break;
                        case "ADD_NICKNAME":   pm.addNickname(pv);   break;
                        case "ADD_NOTE":       pm.addNote(pv);       break;
                        default:               profileHandled = false;
                    }
                    if (profileHandled) {
                        broadcastCommand(cmd[0], pv);
                        continue;
                    }
                }

                // Handle USE_CREDENTIAL server-side — send the password to the
                // requester's tab as an autofill_request. The AI never sees it.
                if ("USE_CREDENTIAL".equals(cmd[0]) && cmd[1] != null) {
                    String credName = cmd[1].trim();
                    JsonObject snap = vault.autofillSnapshot(credName);
                    JsonObject cmdMsg = new JsonObject();
                    cmdMsg.addProperty("type", "command");
                    cmdMsg.addProperty("action", "USE_CREDENTIAL");
                    cmdMsg.addProperty("param", credName);
                    if (snap == null) {
                        cmdMsg.addProperty("error", "No credential named '" + credName + "' in the vault.");
                        broadcast(cmdMsg);
                    } else {
                        cmdMsg.addProperty("success", true);
                        broadcast(cmdMsg);
                        // Separately send the actual auto-fill payload (with the password).
                        JsonObject autofill = new JsonObject();
                        autofill.addProperty("type", "autofill_request");
                        autofill.addProperty("name", snap.get("name").getAsString());
                        autofill.addProperty("url", snap.get("url").getAsString());
                        autofill.addProperty("username", snap.get("username").getAsString());
                        autofill.addProperty("password", snap.get("password").getAsString());
                        // SECURITY: the password is a secret — deliver it only to the device that
                        // asked, never to every logged-in tab/phone. Fall back to a broadcast only
                        // for voice/internal turns that have no originating browser session.
                        if (isSessionConnected(requesterSessionId)) {
                            sendToSession(requesterSessionId, autofill);
                        } else {
                            broadcast(autofill);
                        }
                    }
                    continue;
                }

                // Handle FORGET server-side — drop matching memories from the store.
                // The LLM should emit this when the user says "forget about X".
                if ("FORGET".equals(cmd[0]) && cmd[1] != null) {
                    String topic = cmd[1].trim();
                    int n = memory.forgetByTopic(topic);
                    // Forgetting a topic should also drop the structured facts about
                    // it, otherwise the KG would keep re-injecting what the user
                    // asked us to forget.
                    int kgN = kg.removeByTopic(topic);
                    JsonObject cmdMsg = new JsonObject();
                    cmdMsg.addProperty("type", "command");
                    cmdMsg.addProperty("action", "FORGET");
                    cmdMsg.addProperty("param", topic);
                    cmdMsg.addProperty("count", n + kgN);
                    broadcast(cmdMsg);
                    continue;
                }

                // Handle SPAWN_AGENT server-side — launch a long-running background
                // agent (STRETCH §5). It keeps working on master after the user walks
                // away; progress streams to the AGENTS panel over WS.
                if ("SPAWN_AGENT".equals(cmd[0]) && cmd[1] != null) {
                    String goal = cmd[1].trim();
                    JsonObject cmdMsg = new JsonObject();
                    cmdMsg.addProperty("type", "command");
                    cmdMsg.addProperty("action", "SPAWN_AGENT");
                    if (!goal.isEmpty()) {
                        com.sentient.agent.AgentRecord r = agents.create(goal);
                        cmdMsg.addProperty("param", goal);
                        cmdMsg.addProperty("agentId", r.id);
                    }
                    broadcast(cmdMsg);
                    continue;
                }

                // Handle REMOVE_COMMITMENT server-side
                if ("REMOVE_COMMITMENT".equals(cmd[0]) && cmd[1] != null) {
                    String commitText = cmd[1].trim();
                    ProfileManager.getInstance().removeCommitment(commitText);
                    JsonObject cmdMsg = new JsonObject();
                    cmdMsg.addProperty("type", "command");
                    cmdMsg.addProperty("action", "REMOVE_COMMITMENT");
                    cmdMsg.addProperty("param", commitText);
                    broadcast(cmdMsg);
                    continue;
                }

                // VIEW_DEVICE — capture a screenshot from a named device, feed it into the
                // vision model in a follow-up turn. Frees the user from dragging an image in.
                if ("VIEW_DEVICE".equals(cmd[0]) && cmd[1] != null) {
                    String targetName = cmd[1].trim();
                    String targetSessionId = lookupDeviceSession(targetName);
                    if (targetSessionId == null) {
                        JsonObject warn = new JsonObject();
                        warn.addProperty("type", "system");
                        warn.addProperty("text", "Device '" + targetName + "' is not connected.");
                        broadcast(warn);
                        continue;
                    }
                    String requestId = java.util.UUID.randomUUID().toString();
                    JsonObject captureMsg = new JsonObject();
                    captureMsg.addProperty("type", "capture_screen");
                    captureMsg.addProperty("requestId", requestId);
                    // Empty requesterSessionId tells the device we're not expecting a relay
                    // back to a particular browser — we're consuming the frame server-side.
                    captureMsg.addProperty("requesterSessionId", "");

                    java.util.concurrent.CompletableFuture<String> frameFuture =
                            new java.util.concurrent.CompletableFuture<>();
                    pendingScreenCaptures.put(requestId, frameFuture);
                    sendToSession(targetSessionId, captureMsg);

                    final String capturedText = text;
                    final boolean capturedPlay = playOnServer;
                    final String capturedEngine = engine;
                    frameFuture.orTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                            .thenAccept(jpegBase64 -> {
                                String visionPrompt = "The user asked: \"" + capturedText
                                        + "\". Describe what you see on the screen of " + targetName + ".";
                                handleChat(visionPrompt, capturedPlay, "THINK", jpegBase64,
                                        "screen.jpg", "image/jpeg", capturedEngine);
                            })
                            .exceptionally(ex -> {
                                pendingScreenCaptures.remove(requestId);
                                JsonObject msg = new JsonObject();
                                msg.addProperty("type", "system");
                                msg.addProperty("text",
                                        "Screen capture from '" + targetName + "' "
                                                + (ex instanceof java.util.concurrent.CancellationException
                                                        ? "was declined."
                                                        : "timed out."));
                                broadcast(msg);
                                return null;
                            });
                    continue;
                }

                // REMOTE_OPEN:DeviceName|https://url — tell a connected device to open a URL.
                if ("REMOTE_OPEN".equals(cmd[0]) && cmd[1] != null) {
                    String[] parts = cmd[1].split("\\|", 2);
                    if (parts.length == 2) {
                        String targetDevice = parts[0].trim();
                        String url = parts[1].trim();
                        String targetId = lookupDeviceSession(targetDevice);
                        if (targetId == null) {
                            JsonObject warn = new JsonObject();
                            warn.addProperty("type", "system");
                            warn.addProperty("text", "Device '" + targetDevice + "' is not connected.");
                            broadcast(warn);
                            continue;
                        }
                        JsonObject m = new JsonObject();
                        m.addProperty("type", "remote_action");
                        m.addProperty("action", "OPEN_URL");
                        m.addProperty("url", url);
                        m.addProperty("fromDevice", "master");
                        sendToSession(targetId, m);
                    }
                    continue;
                }

                // OS-level remote actions executed by the native helper on the target device.
                if (java.util.Arrays.asList("TYPE_TEXT", "LAUNCH_APP", "KEY_COMBO", "CLICK_AT")
                        .contains(cmd[0]) && cmd[1] != null) {
                    String[] parts = cmd[1].split("\\|", 2);
                    if (parts.length == 2) {
                        String targetDevice = parts[0].trim();
                        String payload = parts[1].trim();
                        String targetId = lookupHelperSession(targetDevice);
                        if (targetId == null) {
                            JsonObject warn = new JsonObject();
                            warn.addProperty("type", "system");
                            warn.addProperty("text", "Native helper for '" + targetDevice
                                    + "' is not connected.");
                            broadcast(warn);
                            continue;
                        }
                        JsonObject m = new JsonObject();
                        m.addProperty("type", "remote_action");
                        m.addProperty("action", cmd[0]);
                        m.addProperty("fromDevice", "master");
                        switch (cmd[0]) {
                            case "TYPE_TEXT":
                                m.addProperty("text", payload);
                                break;
                            case "LAUNCH_APP":
                                m.addProperty("bundleId", payload);
                                break;
                            case "KEY_COMBO": {
                                com.google.gson.JsonArray keys = new com.google.gson.JsonArray();
                                for (String k : payload.split("\\+")) {
                                    String t = k.trim();
                                    if (!t.isEmpty()) keys.add(t);
                                }
                                m.add("keys", keys);
                                break;
                            }
                            case "CLICK_AT": {
                                String[] xy = payload.split(",", 2);
                                if (xy.length == 2) {
                                    try {
                                        m.addProperty("x", Double.parseDouble(xy[0].trim()));
                                        m.addProperty("y", Double.parseDouble(xy[1].trim()));
                                    } catch (NumberFormatException nfe) {
                                        System.err.println("[WebServer] CLICK_AT payload not numeric: " + payload);
                                        continue;
                                    }
                                }
                                break;
                            }
                        }
                        forwardToHelper(targetId, m);
                    }
                    continue;
                }

                // Handle SET_ALARM / DELETE_ALARM server-side — advertised in
                // Prompts forever but previously implemented nowhere (dead
                // commands). The AlarmService scheduler does the actual ringing.
                if (("SET_ALARM".equals(cmd[0]) || "DELETE_ALARM".equals(cmd[0]))
                        && cmd[1] != null) {
                    String alarmTime = com.sentient.service.AlarmService
                            .normalizeTime(cmd[1].trim());
                    if (alarmTime == null) {
                        JsonObject warn = new JsonObject();
                        warn.addProperty("type", "system");
                        warn.addProperty("text", "Invalid alarm time '" + cmd[1].trim()
                                + "' — expected HH:mm (24h).");
                        broadcast(warn);
                        continue;
                    }
                    if ("SET_ALARM".equals(cmd[0])) {
                        ProfileManager.getInstance().addAlarm(alarmTime);
                        broadcastCommand("ALARM_SET", alarmTime);
                    } else {
                        ProfileManager.getInstance().removeAlarm(alarmTime);
                        broadcastCommand("ALARM_DELETED", alarmTime);
                    }
                    continue;
                }

                JsonObject cmdMsg = new JsonObject();
                cmdMsg.addProperty("type", "command");
                cmdMsg.addProperty("action", cmd[0]);
                if (cmd[1] != null)
                    cmdMsg.addProperty("param", cmd[1]);
                broadcast(cmdMsg);
            }

            // Command-only replies (e.g. just [CMD:SWITCH_TASKS]) strip to empty —
            // don't synthesize empty TTS or stream a blank word. The server-side
            // command side effects already ran above, so just close the turn.
            if (cleanResponse.isBlank()) {
                JsonObject done = new JsonObject();
                done.addProperty("type", "chat_done");
                broadcast(done);
                if (shouldContinue && listener != null) {
                    if (playOnServer) {
                        listener.startListening();
                    } else {
                        JsonObject rec = new JsonObject();
                        rec.addProperty("type", "web_record");
                        broadcast(rec);
                    }
                }
                return;
            }

            // Per-turn response control — this turn owns its active flag + threads.
            Turn turn = new Turn();
            currentTurn = turn;

            // Generate TTS audio
            TextToSpeech tts = new TextToSpeech();
            TextToSpeech.AudioResult audioResult = tts.generateAudio(cleanResponse);

            // Calculate per-word delay
            String[] words = cleanResponse.split("\\s+");
            long msPerWord = 50;
            if (audioResult != null && words.length > 0) {
                msPerWord = Math.max(20, Math.min(200, audioResult.durationMs / words.length));
            }
            final long delay = msPerWord;

            // Stream text word-by-word
            // NOTE: This thread should NOT be stopped by the audio thread finishing.
            // Only manual "stop" should cancel it.
            Thread streamThread = new Thread(() -> {
                for (String word : words) {
                    JsonObject wordMsg = new JsonObject();
                    wordMsg.addProperty("type", "chat_word");
                    wordMsg.addProperty("word", word);
                    broadcast(wordMsg);
                    
                    if (turn.active) {
                        try {
                            Thread.sleep(delay);
                        } catch (InterruptedException e) {
                            turn.active = false; // flush remainder instantly
                        }
                    }
                }
                JsonObject done = new JsonObject();
                done.addProperty("type", "chat_done");
                broadcast(done);
            });
            streamThread.setDaemon(true);
            turn.streamThread = streamThread;
            streamThread.start();

            // Play audio simultaneously
            if (audioResult != null) {
                // Read WAV file and broadcast it to web clients
                try {
                    byte[] audioBytes = java.nio.file.Files.readAllBytes(audioResult.file.toPath());
                    String base64Audio = java.util.Base64.getEncoder().encodeToString(audioBytes);
                    JsonObject audioMsg = new JsonObject();
                    audioMsg.addProperty("type", "tts_audio");
                    audioMsg.addProperty("audioData", base64Audio);
                    broadcast(audioMsg);
                } catch (Exception e) {
                    System.err.println("[WebServer] Failed to encode audio for web clients.");
                }

                Thread audioThread = new Thread(() -> {
                    if (playOnServer) {
                        if (listener != null)
                            listener.setTtsSpeaking(true);
                        try {
                            tts.playFile(audioResult.file);
                        } finally {
                            if (listener != null)
                                listener.setTtsSpeaking(false);
                        }
                    } else {
                        // Web client is playing the audio, just wait for duration
                        try {
                            Thread.sleep(audioResult.durationMs);
                        } catch (InterruptedException ignored) {}
                    }

                    // Wait for stream thread to finish (don't cut it off)
                    try {
                        streamThread.join(30000); // wait up to 30s
                    } catch (InterruptedException ignored) {
                    }

                    boolean wasStopped = !turn.active;
                    turn.active = false;

                    if (shouldContinue && !wasStopped && listener != null) {
                        try {
                            Thread.sleep(playOnServer ? 500 : 1500);
                        } catch (InterruptedException ignored) {
                        }
                        if (playOnServer) {
                            System.out.println("[WebServer] AI wants to continue — activating server mic");
                            listener.startListening();
                        } else {
                            System.out.println("[WebServer] AI wants to continue — prompting web UI");
                            JsonObject recMsg = new JsonObject();
                            recMsg.addProperty("type", "web_record");
                            broadcast(recMsg);
                        }
                    }

                    // Temp WAV is fully consumed now (bytes already broadcast + any
                    // server playback done). Delete it so an always-on server doesn't
                    // fill the temp dir — deleteOnExit alone only fires at JVM shutdown.
                    try { java.nio.file.Files.deleteIfExists(audioResult.file.toPath()); }
                    catch (Exception ignored) {}
                });
                audioThread.setDaemon(true);
                turn.audioThread = audioThread;
                audioThread.start();
            } else {
                // No audio — wait for stream to finish, then continue
                Thread contThread = new Thread(() -> {
                    try {
                        streamThread.join(30000);
                    } catch (InterruptedException ignored) {
                    }
                    boolean wasStopped = !turn.active;
                    turn.active = false;
                    if (shouldContinue && !wasStopped && listener != null) {
                        try {
                            Thread.sleep(1000);
                        } catch (InterruptedException ignored) {
                        }
                        listener.startListening();
                    }
                });
                contThread.setDaemon(true);
                contThread.start();
            }
        });
    }

    private void stopResponse() {
        Turn t = currentTurn;
        if (t != null) {
            t.active = false;
            Thread st = t.streamThread;
            if (st != null) st.interrupt();
            Thread at = t.audioThread;
            if (at != null) at.interrupt(); // also stop the audio/continue thread
        }
        TextToSpeech.stopPlayback();
        if (listener != null) {
            listener.cancelTranscription();
            listener.setTtsSpeaking(false); // ensure TTS flag is cleared
        }
        // Notify frontend that recording/listening stopped
        JsonObject stateMsg = new JsonObject();
        stateMsg.addProperty("type", "voice_state");
        stateMsg.addProperty("listening", false);
        broadcast(stateMsg);
        System.out.println("[WebServer] Response stopped.");
    }

    /**
     * Pick a concrete engine name when the user has selected "auto". Order matches
     * the doc in {@code STRETCH.md §4}: prefer OpenClaw (richer routing + tools),
     * fall back to Groq (fastest cloud path with a key), then Local (always-on).
     */
    private String pickAutoEngine() {
        if (openClaw.isGatewayUp()) return "openclaw";
        if (groq.hasApiKey()) return "groq";
        if (localLlm.isUp()) return "local";
        // Nothing's actually up — let the explicit Groq path produce its own
        // "key missing" or "network down" message rather than guessing harder.
        return "groq";
    }

    /**
     * Engine resolution for the agent runtime (STRETCH §5). Same preference
     * order as {@link #pickAutoEngine}, but returns {@code "none"} when nothing
     * is reachable so an agent fails fast with a clear reason instead of
     * silently producing an error banner.
     */
    private String resolveAgentEngine() {
        if (openClaw.isGatewayUp()) return "openclaw";
        if (groq.hasApiKey()) return "groq";
        if (localLlm.isUp()) return "local";
        return "none";
    }

    /**
     * History-free single-shot completion routed to the best reachable engine.
     * This is the {@code AgentLlm} the runtime calls; it throws when no engine is
     * available or the call fails, which the runtime turns into a FAILED agent.
     */
    private String agentComplete(String systemPrompt, String userPrompt) throws Exception {
        switch (resolveAgentEngine()) {
            case "openclaw": return openClaw.complete(systemPrompt, userPrompt);
            case "groq":     return groq.complete(systemPrompt, userPrompt);
            case "local":    return localLlm.complete(systemPrompt, userPrompt);
            default: throw new IllegalStateException(
                    "No LLM engine is reachable. Configure OpenClaw, a Groq API key, "
                    + "or a local LLM under Settings, then resume the agent.");
        }
    }

    private List<String[]> extractCommands(String response) {
        List<String[]> commands = new ArrayList<>();
        Matcher matcher = CMD_PATTERN.matcher(response);
        while (matcher.find()) {
            commands.add(new String[] { matcher.group(1), matcher.group(2) });
        }
        return commands;
    }

    /**
     * Appends the system's local timezone offset to a datetime string if it's
     * missing.
     * e.g. "2026-03-25T10:00" → "2026-03-25T10:00:00-07:00"
     */
    private String ensureTimezoneOffset(String dt) {
        if (dt == null || dt.isEmpty() || dt.length() <= 10)
            return dt; // date-only or empty
        // Already has offset like +HH:MM, -HH:MM, or Z
        if (dt.matches(".*[+-]\\d{2}:\\d{2}$") || dt.endsWith("Z"))
            return dt;
        // Append seconds if missing (2026-03-25T10:00 → 2026-03-25T10:00:00)
        if (dt.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}$")) {
            dt = dt + ":00";
        }
        // Append local timezone offset
        String offset = ZonedDateTime.now().getOffset().toString(); // e.g. "-07:00"
        return dt + offset;
    }

    // ── REST Endpoints ──────────────────────────────────

    private void setupRestEndpoints() {
        // Get profile
        app.get("/api/profile", ctx -> {
            ctx.json(ProfileManager.getInstance().getUserProfile());
        });

        // Update profile field
        app.put("/api/profile", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            ProfileManager pm = ProfileManager.getInstance();

            if (body.has("username"))
                pm.setUsername(body.get("username").getAsString());

            ctx.json(pm.getUserProfile());
        });

        // ── Task Lists CRUD ────────────────────────────────

        // Get all task lists
        app.get("/api/tasklists", ctx -> {
            ctx.json(ProfileManager.getInstance().getTaskLists());
        });

        // Create a new task list
        app.post("/api/tasklists", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String name = body.has("name") ? body.get("name").getAsString().trim() : "";
            if (name.isEmpty()) {
                ctx.status(400).result("{\"error\":\"List name required\"}");
                return;
            }
            ProfileManager.getInstance().addTaskList(name);
            ctx.json(ProfileManager.getInstance().getTaskLists());
        });

        // Delete a task list
        app.delete("/api/tasklists/{name}", ctx -> {
            String name = ctx.pathParam("name");
            ProfileManager.getInstance().removeTaskList(name);
            ctx.json(ProfileManager.getInstance().getTaskLists());
        });

        // Add task to a specific list
        app.post("/api/tasklists/{name}/tasks", ctx -> {
            String listName = ctx.pathParam("name");
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String title = body.has("title") ? body.get("title").getAsString().trim() : "";
            String desc = body.has("description") ? body.get("description").getAsString().trim() : "";
            String date = body.has("dueDate") ? body.get("dueDate").getAsString().trim() : "";

            if (!date.isEmpty()) {
                try {
                    LocalDate.parse(date);
                } catch (DateTimeParseException e) {
                    ctx.status(400).result("Invalid date format. Use YYYY-MM-DD.");
                    return;
                }
            }

            if (!title.isEmpty()) {
                ProfileManager.getInstance().addTaskToList(listName, title, desc, date);
                ProfileManager.TaskItem added = ProfileManager.getInstance().findTask(listName, title);
                if (added != null) pushTaskToGoogle(listName, added);
                ctx.json(ProfileManager.getInstance().getTaskLists());
            } else {
                ctx.status(400).result("Title required.");
            }
        });

        // Remove task from a specific list
        app.delete("/api/tasklists/{name}/tasks/{title}", ctx -> {
            String listName = ctx.pathParam("name");
            String title = ctx.pathParam("title");
            ProfileManager.TaskItem before = ProfileManager.getInstance().findTask(listName, title);
            if (before != null) deleteTaskOnGoogle(listName, before);
            ProfileManager.getInstance().removeTaskFromList(listName, title);
            ctx.json(ProfileManager.getInstance().getTaskLists());
        });

        // Legacy flat tasks (backward compat for AI commands)
        app.get("/api/tasks", ctx -> {
            ctx.json(ProfileManager.getInstance().getAllTasks());
        });

        app.post("/api/tasks", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String title = body.has("title") ? body.get("title").getAsString().trim() : "";
            String desc = body.has("description") ? body.get("description").getAsString().trim() : "";
            String date = body.has("dueDate") ? body.get("dueDate").getAsString().trim() : "";
            if (!title.isEmpty()) {
                ProfileManager.getInstance().addTask(title, desc, date);
                ProfileManager.TaskItem added = ProfileManager.getInstance().findTaskAnywhere(title);
                if (added != null) {
                    String listName = ProfileManager.getInstance().listNameForTask(added);
                    if (listName != null) pushTaskToGoogle(listName, added);
                }
                ctx.json(ProfileManager.getInstance().getAllTasks());
            } else {
                ctx.status(400).result("Title required.");
            }
        });

        app.delete("/api/tasks/{title}", ctx -> {
            String title = ctx.pathParam("title");
            ProfileManager.TaskItem before = ProfileManager.getInstance().findTaskAnywhere(title);
            if (before != null) {
                String listName = ProfileManager.getInstance().listNameForTask(before);
                if (listName != null) deleteTaskOnGoogle(listName, before);
            }
            ProfileManager.getInstance().removeTask(title);
            ctx.json(ProfileManager.getInstance().getAllTasks());
        });

        // Commitments CRUD
        app.get("/api/commitments", ctx -> {
            ctx.json(ProfileManager.getInstance().getUserProfile().commitments);
        });

        app.post("/api/commitments", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String text = body.has("text") ? body.get("text").getAsString().trim() : "";
            if (!text.isEmpty()) {
                ProfileManager.getInstance().addCommitment(text);
                ctx.json(ProfileManager.getInstance().getUserProfile().commitments);
            } else {
                ctx.status(400).result("Text required.");
            }
        });

        app.delete("/api/commitments/{name}", ctx -> {
            String name = ctx.pathParam("name");
            ProfileManager.getInstance().removeCommitment(name);
            ctx.json(ProfileManager.getInstance().getUserProfile().commitments);
        });

        // Alarms CRUD — alarms live in the profile as "HH:mm" strings; the
        // AlarmService scheduler rings them.
        app.get("/api/alarms", ctx -> {
            ctx.result(alarmsJson().toString());
            ctx.contentType("application/json");
        });

        app.post("/api/alarms", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String time = body.has("time") ? body.get("time").getAsString().trim() : "";
            String normalized = com.sentient.service.AlarmService.normalizeTime(time);
            if (normalized == null) {
                JsonObject err = new JsonObject();
                err.addProperty("error", "time must be HH:mm (24h)");
                ctx.status(400).result(err.toString());
                ctx.contentType("application/json");
                return;
            }
            ProfileManager.getInstance().addAlarm(normalized);
            ctx.status(201).result(alarmsJson().toString());
            ctx.contentType("application/json");
        });

        app.delete("/api/alarms/{time}", ctx -> {
            ProfileManager.getInstance().removeAlarm(ctx.pathParam("time"));
            ctx.result(alarmsJson().toString());
            ctx.contentType("application/json");
        });

        // ── Spotify Endpoints ──────────────────────────────

        // Auth: redirect to Spotify login
        app.get("/api/spotify/auth", ctx -> {
            String url = spotify.getAuthorizationUrl();
            ctx.redirect(url);
        });

        // OAuth callback
        app.get("/api/spotify/callback", ctx -> {
            String code = ctx.queryParam("code");
            String error = ctx.queryParam("error");
            if (error != null) {
                ctx.html(
                        "<html><body style='background:#0d0d0d;color:#f87171;font-family:monospace;display:flex;align-items:center;justify-content:center;height:100vh'><h2>Spotify authorization denied.</h2></body></html>");
                return;
            }
            if (code != null && spotify.handleCallback(code)) {
                ctx.html(
                        "<html><body style='background:#0d0d0d;color:#4ade80;font-family:monospace;display:flex;align-items:center;justify-content:center;height:100vh'><h2>✓ Spotify connected! You can close this tab.</h2><script>setTimeout(()=>window.close(),2000)</script></body></html>");
            } else {
                ctx.html(
                        "<html><body style='background:#0d0d0d;color:#f87171;font-family:monospace;display:flex;align-items:center;justify-content:center;height:100vh'><h2>Spotify auth failed. Try again.</h2></body></html>");
            }
        });

        // Auth status — actually probes /v1/me, not just a flag check.
        app.get("/api/spotify/status", ctx -> {
            ctx.result(spotify.getAuthHealth().toString());
            ctx.contentType("application/json");
        });

        // Access token for Web Playback SDK
        app.get("/api/spotify/token", ctx -> {
            JsonObject token = new JsonObject();
            if (spotify.isAuthenticated()) {
                token.addProperty("token", spotify.getAccessToken());
            } else {
                token.addProperty("token", "");
            }
            ctx.json(token);
        });

        // User playlists
        app.get("/api/spotify/playlists", ctx -> {
            ctx.result(spotify.getUserPlaylists().toString());
            ctx.contentType("application/json");
        });

        // Featured/curated playlists
        app.get("/api/spotify/featured", ctx -> {
            ctx.result(spotify.getFeaturedPlaylists().toString());
            ctx.contentType("application/json");
        });

        // Playlist tracks
        app.get("/api/spotify/playlist/{id}/tracks", ctx -> {
            String id = ctx.pathParam("id");
            ctx.result(spotify.getPlaylistTracks(id).toString());
            ctx.contentType("application/json");
        });

        // Saved (Liked) tracks — not restricted by Spotify dev-mode policy
        app.get("/api/spotify/saved", ctx -> {
            ctx.result(spotify.getSavedTracks().toString());
            ctx.contentType("application/json");
        });

        // Recently played — not restricted by Spotify dev-mode policy
        app.get("/api/spotify/recent", ctx -> {
            ctx.result(spotify.getRecentlyPlayed().toString());
            ctx.contentType("application/json");
        });

        // Probe whether the Spotify app has extended quota (vs. dev-mode lock on playlist tracks).
        app.get("/api/spotify/access", ctx -> {
            ctx.result(spotify.probeExtendedQuota().toString());
            ctx.contentType("application/json");
        });

        // Search
        app.get("/api/spotify/search", ctx -> {
            String q = ctx.queryParam("q");
            if (q == null || q.isEmpty()) {
                ctx.status(400).result("Query parameter 'q' required.");
                return;
            }
            ctx.result(spotify.searchTracks(q).toString());
            ctx.contentType("application/json");
        });

        // Play
        app.post("/api/spotify/play", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String uri = body.has("uri") ? body.get("uri").getAsString() : "";
            String deviceId = body.has("device_id") ? body.get("device_id").getAsString() : null;
            JsonObject result = new JsonObject();
            result.addProperty("success", spotify.play(uri, deviceId));
            ctx.json(result);
        });

        // Pause
        app.post("/api/spotify/pause", ctx -> {
            JsonObject result = new JsonObject();
            result.addProperty("success", spotify.pause());
            ctx.json(result);
        });

        // Resume
        app.post("/api/spotify/resume", ctx -> {
            JsonObject result = new JsonObject();
            result.addProperty("success", spotify.resume());
            ctx.json(result);
        });

        // Skip next
        app.post("/api/spotify/skip", ctx -> {
            JsonObject result = new JsonObject();
            result.addProperty("success", spotify.skipNext());
            ctx.json(result);
        });

        // Previous
        app.post("/api/spotify/previous", ctx -> {
            JsonObject result = new JsonObject();
            result.addProperty("success", spotify.skipPrevious());
            ctx.json(result);
        });

        // Playback state
        app.get("/api/spotify/playback", ctx -> {
            ctx.result(spotify.getPlaybackState().toString());
            ctx.contentType("application/json");
        });

        // AI DJ
        app.post("/api/spotify/ai-dj", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String mood = body.has("mood") ? body.get("mood").getAsString() : "chill vibes";
            String deviceId = body.has("device_id") ? body.get("device_id").getAsString() : null;
            try {
                JsonObject djResult = spotify.aiDjPick(mood, groq).get();
                // Auto-play if we got tracks and a device
                if (djResult.has("uris") && djResult.get("uris").getAsJsonArray().size() > 0) {
                    java.util.List<String> uris = new java.util.ArrayList<>();
                    djResult.get("uris").getAsJsonArray().forEach(u -> uris.add(u.getAsString()));
                    spotify.playTracks(uris, deviceId);
                }
                ctx.result(djResult.toString());
                ctx.contentType("application/json");
            } catch (Exception e) {
                ctx.status(500).result("{\"error\":\"" + e.getMessage() + "\"}");
            }
        });

        // Available devices
        app.get("/api/spotify/devices", ctx -> {
            ctx.result(spotify.getAvailableDevices().toString());
            ctx.contentType("application/json");
        });

        // Transfer playback to device
        app.post("/api/spotify/transfer", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String deviceId = body.has("device_id") ? body.get("device_id").getAsString() : "";
            JsonObject result = new JsonObject();
            result.addProperty("success", spotify.transferPlayback(deviceId));
            ctx.json(result);
        });

        // Create playlist
        app.post("/api/spotify/playlist/create", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String name = body.has("name") ? body.get("name").getAsString() : "";
            String description = body.has("description") ? body.get("description").getAsString() : "";
            boolean isPublic = body.has("public") ? body.get("public").getAsBoolean() : false;
            if (name.isEmpty()) {
                ctx.status(400).result("{\"error\":\"Playlist name required\"}");
                return;
            }
            JsonObject playlist = spotify.createPlaylist(name, description, isPublic);
            if (playlist != null && playlist.has("id")) {
                ctx.result(playlist.toString());
                ctx.contentType("application/json");
            } else if (playlist != null && playlist.has("error")) {
                int statusCode = playlist.has("statusCode") ? playlist.get("statusCode").getAsInt() : 500;
                ctx.status(statusCode).result(playlist.toString());
            } else {
                ctx.status(500).result("{\"error\":\"Failed to create playlist\"}");
            }
        });

        // Add tracks to playlist
        app.post("/api/spotify/playlist/{id}/tracks", ctx -> {
            String id = ctx.pathParam("id");
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            java.util.List<String> uris = new java.util.ArrayList<>();
            if (body.has("uris")) {
                body.get("uris").getAsJsonArray().forEach(u -> uris.add(u.getAsString()));
            }
            if (uris.isEmpty()) {
                ctx.status(400).result("{\"error\":\"No track URIs provided\"}");
                return;
            }
            JsonObject result = new JsonObject();
            result.addProperty("success", spotify.addTracksToPlaylist(id, uris));
            ctx.json(result);
        });

        // ── Automation Endpoints ──────────────────────────────

        // List configured automations
        app.get("/api/automation", ctx -> {
            ctx.result(automation.listAutomations().toString());
            ctx.contentType("application/json");
        });

        // Register a new webhook at runtime
        app.post("/api/automation/register", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String name = body.has("name") ? body.get("name").getAsString() : "";
            String url = body.has("url") ? body.get("url").getAsString() : "";
            if (name.isEmpty() || url.isEmpty()) {
                ctx.status(400).result("{\"error\":\"'name' and 'url' are required\"}");
                return;
            }
            automation.registerWebhook(name, url);
            JsonObject result = new JsonObject();
            result.addProperty("success", true);
            result.addProperty("message", "Registered automation: " + name);
            ctx.json(result);
        });

        // Trigger an automation by name
        app.post("/api/automation/trigger", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String name = body.has("name") ? body.get("name").getAsString() : "";
            if (name.isEmpty()) {
                ctx.status(400).result("{\"error\":\"'name' is required\"}");
                return;
            }
            JsonObject params = body.has("params") ? body.getAsJsonObject("params") : null;
            try {
                JsonObject result = automation.trigger(name, params).get();
                int status = result.has("success") && result.get("success").getAsBoolean() ? 200 : 500;
                ctx.status(status).result(result.toString());
                ctx.contentType("application/json");
            } catch (Exception e) {
                ctx.status(500).result("{\"error\":\"" + e.getMessage() + "\"}");
            }
        });

        // ── Google Tasks Endpoints ────────────────────────────

        // Auth status — actually probes Google Tasks, not just a flag.
        app.get("/api/tasks/google/status", ctx -> {
            ctx.result(googleTasks.getAuthHealth().toString());
            ctx.contentType("application/json");
        });

        // Start OAuth flow — redirect user to Google
        app.get("/api/tasks/google/auth", ctx -> {
            if (!googleTasks.isConfigured()) {
                ctx.html("<html><body style='font-family:monospace'>" +
                        "<h2>Google Tasks not configured</h2>" +
                        "<p>Add <code>GOOGLE_CLIENT_ID</code> and <code>GOOGLE_CLIENT_SECRET</code> " +
                        "to your <code>.env</code> file and restart.</p></body></html>");
                return;
            }
            ctx.redirect(googleTasks.getAuthorizationUrl());
        });

        // OAuth callback
        app.get("/api/tasks/google/callback", ctx -> {
            String code = ctx.queryParam("code");
            String error = ctx.queryParam("error");
            if (error != null) {
                ctx.html("<html><body style='background:#0d0d0d;color:#f87171;font-family:monospace;" +
                        "display:flex;align-items:center;justify-content:center;height:100vh'>" +
                        "<h2>Google authorization denied.</h2></body></html>");
                return;
            }
            if (code != null && googleTasks.handleCallback(code)) {
                // The Tasks + Calendar services share the same token file. Tell Calendar
                // to re-read it so we don't end up with a stale refresh_token on its side.
                googleCalendar.refreshFromDisk();
                ctx.html("<html><body style='background:#0d0d0d;color:#4ade80;font-family:monospace;" +
                        "display:flex;align-items:center;justify-content:center;height:100vh'>" +
                        "<h2>✓ Google connected (Tasks + Calendar). You can close this tab.</h2>" +
                        "<script>setTimeout(()=>window.close(),2000)</script></body></html>");
            } else {
                ctx.html("<html><body style='background:#0d0d0d;color:#f87171;font-family:monospace;" +
                        "display:flex;align-items:center;justify-content:center;height:100vh'>" +
                        "<h2>Google Tasks auth failed. Try again.</h2></body></html>");
            }
        });

        // Push local tasks → Google Tasks
        app.post("/api/tasks/google/push", ctx -> {
            try {
                JsonObject result = googleTasks.pushTasks().get();
                int status = result.has("error") ? 500 : 200;
                ctx.status(status).result(result.toString());
                ctx.contentType("application/json");
            } catch (Exception e) {
                ctx.status(500).result("{\"error\":\"" + e.getMessage() + "\"}");
            }
        });

        // Pull Google Tasks → local tasks
        app.post("/api/tasks/google/pull", ctx -> {
            try {
                JsonObject result = googleTasks.pullTasks().get();
                int status = result.has("error") ? 500 : 200;
                ctx.status(status).result(result.toString());
                ctx.contentType("application/json");
            } catch (Exception e) {
                ctx.status(500).result("{\"error\":\"" + e.getMessage() + "\"}");
            }
        });

        // ── Google Calendar Endpoints ─────────────────────────

        // Refresh authentication file (shared with Tasks)
        app.post("/api/calendar/refresh-auth", ctx -> {
            googleCalendar.refreshFromDisk();
            ctx.status(200).result("{\"success\":true}");
        });

        // Auth status — actually probes Google Calendar, not just a flag.
        app.get("/api/calendar/status", ctx -> {
            ctx.result(googleCalendar.getAuthHealth().toString());
            ctx.contentType("application/json");
        });

        // List events (local fallback if unauthenticated)
        app.get("/api/calendar/events", ctx -> {
            String daysParam = ctx.queryParam("days");
            int days = 30;
            if (daysParam != null) {
                try { days = Integer.parseInt(daysParam.trim()); }
                catch (NumberFormatException ignored) { /* keep default 30 on bad input */ }
            }

            if (googleCalendar.isAuthenticated()) {
                try {
                    JsonObject result = googleCalendar.listEvents(days).get();
                    if (result.has("error")) {
                        ctx.status(500).result(result.toString());
                        ctx.contentType("application/json");
                        return;
                    }
                    // Attach locally managed events as well
                    com.google.gson.JsonArray eventsList = result.has("events") ? result.getAsJsonArray("events")
                            : new com.google.gson.JsonArray();
                    for (ProfileManager.EventItem e : ProfileManager.getInstance().getUserProfile().events) {
                        JsonObject localEv = new JsonObject();
                        localEv.addProperty("id", e.id);
                        localEv.addProperty("title", e.title);
                        localEv.addProperty("description", e.description);
                        localEv.addProperty("start", e.start);
                        localEv.addProperty("end", e.end);
                        localEv.addProperty("allDay", e.allDay);
                        localEv.addProperty("isLocal", true);
                        eventsList.add(localEv);
                    }
                    result.add("events", eventsList);
                    result.addProperty("count", eventsList.size());
                    ctx.result(result.toString());
                    ctx.contentType("application/json");
                } catch (Exception e) {
                    ctx.status(500).result("{\"error\":\"" + e.getMessage() + "\"}");
                }
            } else {
                // Fallback to local
                JsonObject result = new JsonObject();
                com.google.gson.JsonArray eventsList = new com.google.gson.JsonArray();
                for (ProfileManager.EventItem e : ProfileManager.getInstance().getUserProfile().events) {
                    JsonObject localEv = new JsonObject();
                    localEv.addProperty("id", e.id);
                    localEv.addProperty("title", e.title);
                    localEv.addProperty("description", e.description);
                    localEv.addProperty("start", e.start);
                    localEv.addProperty("end", e.end);
                    localEv.addProperty("allDay", e.allDay);
                    localEv.addProperty("isLocal", true);
                    eventsList.add(localEv);
                }
                result.add("events", eventsList);
                result.addProperty("count", eventsList.size());
                ctx.result(result.toString());
                ctx.contentType("application/json");
            }
        });

        // Add event (local fallback if unauthenticated)
        app.post("/api/calendar/events", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String title = body.has("title") ? body.get("title").getAsString() : "Untitled";
            String desc = body.has("description") ? body.get("description").getAsString() : "";
            String start = body.has("start") ? body.get("start").getAsString() : "";
            String end = body.has("end") ? body.get("end").getAsString() : start;

            // Ensure timezone offset is present
            start = ensureTimezoneOffset(start);
            end = ensureTimezoneOffset(end);

            if (googleCalendar.isAuthenticated()) {
                try {
                    JsonObject result = googleCalendar.createEvent(title, desc, start, end).get();
                    int status = result.has("error") ? 500 : 200;
                    ctx.status(status).result(result.toString());
                    ctx.contentType("application/json");
                } catch (Exception e) {
                    ctx.status(500).result("{\"error\":\"" + e.getMessage() + "\"}");
                }
            } else {
                ProfileManager.EventItem event = new ProfileManager.EventItem();
                event.title = title;
                event.description = desc;
                event.start = start;
                event.end = end;
                event.allDay = start.length() <= 10;
                ProfileManager.getInstance().addEvent(event);
                ctx.status(200).result("{\"success\":true, \"message\":\"Saved locally\"}");
            }
        });

        // Delete event
        app.delete("/api/calendar/events/{id}", ctx -> {
            String id = ctx.pathParam("id");
            if (googleCalendar.isAuthenticated()) {
                // Let's check if it exists in local first
                boolean isLocal = ProfileManager.getInstance().getUserProfile().events.stream()
                        .anyMatch(e -> e.id.equals(id));
                if (isLocal) {
                    ProfileManager.getInstance().removeEvent(id);
                    ctx.status(200).result("{\"success\":true}");
                    return;
                }
                try {
                    JsonObject result = googleCalendar.deleteEvent(id).get();
                    int status = result.has("error") ? 500 : 200;
                    ctx.status(status).result(result.toString());
                    ctx.contentType("application/json");
                } catch (Exception e) {
                    ctx.status(500).result("{\"error\":\"" + e.getMessage() + "\"}");
                }
            } else {
                ProfileManager.getInstance().removeEvent(id);
                ctx.status(200).result("{\"success\":true}");
            }
        });

        // ── OpenClaw Endpoints ─────────────────────────────────

        // Status: is the binary installed, is the gateway reachable, where is the config?
        app.get("/api/openclaw/status", ctx -> {
            JsonObject status = openClaw.getConnectionStatus();
            status.addProperty("installed", openClawConfig.isInstalled());
            status.addProperty("gatewayUp", openClaw.isGatewayUp());
            status.addProperty("configPath", openClawConfig.configPath().toString());
            String bin = openClawConfig.findOpenClawBinary();
            if (bin != null) status.addProperty("binary", bin);
            ctx.json(status);
        });

        // GET current remote-gateway configuration (token masked).
        app.get("/api/openclaw/connection", ctx -> {
            ctx.result(openClaw.getConnectionStatus().toString());
            ctx.contentType("application/json");
        });

        // POST to update local vs remote mode + remote credentials.
        app.post("/api/openclaw/connection", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            boolean useRemote = body.has("useRemote") && body.get("useRemote").getAsBoolean();
            String remoteUrl = getStr(body, "remoteBaseUrl", "");
            String remoteToken = getStr(body, "remoteAuthToken", "");
            openClaw.setRemoteGateway(remoteUrl, remoteToken);
            openClaw.setUseRemote(useRemote);
            JsonObject result = openClaw.getConnectionStatus();
            result.addProperty("success", true);
            result.addProperty("gatewayUp", openClaw.isGatewayUp());
            ctx.result(result.toString());
            ctx.contentType("application/json");
        });

        // Read the current OpenClaw config (sanitized: API keys masked).
        app.get("/api/openclaw/config", ctx -> {
            JsonObject cfg = openClawConfig.loadConfig();
            // Mask any value under "secrets"
            if (cfg.has("secrets") && cfg.get("secrets").isJsonObject()) {
                JsonObject masked = new JsonObject();
                JsonObject secrets = cfg.getAsJsonObject("secrets");
                for (String k : secrets.keySet()) masked.addProperty(k, "••••••");
                cfg.add("secrets", masked);
            }
            ctx.result(cfg.toString());
            ctx.contentType("application/json");
        });

        // Set provider + key + model, write the config, restart the gateway.
        app.post("/api/openclaw/provider", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String provider = getStr(body, "provider", "anthropic");
            String apiKey   = getStr(body, "apiKey", "");
            String model    = getStr(body, "model", "");
            String baseUrl  = getStr(body, "baseUrl", "");
            String apiType  = getStr(body, "apiType", "openai-completions");
            String gwToken  = getStr(body, "gatewayToken", "");

            try {
                openClawConfig.applyProvider(provider, apiKey, model, baseUrl, apiType, gwToken);
            } catch (Exception e) {
                ctx.status(500).result("{\"error\":\"Failed to write config: " + e.getMessage().replace("\"", "'") + "\"}");
                ctx.contentType("application/json");
                return;
            }

            // Update the running OpenClawService too (so the next chat uses the right model + token)
            openClaw.setAuthToken(gwToken);
            if (!model.isBlank()) {
                String fq = model.contains("/") ? model : provider + "/" + model;
                openClaw.setDefaultModel(fq);
            }

            JsonObject result = new JsonObject();
            result.addProperty("success", true);

            if (openClawConfig.isInstalled()) {
                String restart = openClawConfig.restartGateway();
                result.addProperty("restart", restart);
                result.addProperty("message", "Config saved. " + restart);
            } else {
                result.addProperty("message", "Config saved. OpenClaw binary not found — install it, then start the gateway.");
            }

            ctx.result(result.toString());
            ctx.contentType("application/json");
        });

        // Set Composio consumer key + enabled toolkits.
        app.post("/api/openclaw/composio", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String key = getStr(body, "consumerKey", "");
            java.util.List<String> enabled = new java.util.ArrayList<>();
            if (body.has("enabled") && body.get("enabled").isJsonArray()) {
                for (com.google.gson.JsonElement e : body.getAsJsonArray("enabled")) {
                    enabled.add(e.getAsString());
                }
            }
            try {
                openClawConfig.applyComposio(key, enabled);
            } catch (Exception e) {
                ctx.status(500).result("{\"error\":\"Failed to write config: " + e.getMessage().replace("\"", "'") + "\"}");
                ctx.contentType("application/json");
                return;
            }

            JsonObject result = new JsonObject();
            result.addProperty("success", true);
            if (openClawConfig.isInstalled()) {
                String restart = openClawConfig.restartGateway();
                result.addProperty("restart", restart);
                result.addProperty("message", "Composio config saved. " + restart);
            } else {
                result.addProperty("message", "Composio config saved. Install OpenClaw to activate.");
            }
            ctx.result(result.toString());
            ctx.contentType("application/json");
        });

        // One-shot probe: send a tiny prompt through the gateway and return what comes back.
        app.post("/api/openclaw/test", ctx -> {
            if (!openClaw.isGatewayUp()) {
                ctx.status(503).result("{\"error\":\"OpenClaw gateway is not reachable at " + openClaw.getBaseUrl() + "\"}");
                ctx.contentType("application/json");
                return;
            }
            String reply = openClaw.testChat();
            JsonObject result = new JsonObject();
            if (reply.startsWith("Error:") || reply.startsWith("Sorry,")) {
                result.addProperty("error", reply);
                ctx.status(502);
            } else {
                result.addProperty("success", true);
                result.addProperty("reply", reply);
            }
            ctx.result(result.toString());
            ctx.contentType("application/json");
        });

        // ── Local LLM (llama.cpp / Ollama / LM Studio / vLLM …) ──
        // The user runs the model server themselves; we just speak the OpenAI
        // compat HTTP shape against whichever URL they configure.
        app.get("/api/local-llm/status", ctx -> {
            ctx.result(localLlm.getStatus().toString());
            ctx.contentType("application/json");
        });

        app.post("/api/local-llm/config", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            if (body.has("baseUrl")) localLlm.setBaseUrl(getStr(body, "baseUrl", ""));
            if (body.has("model")) localLlm.setModel(getStr(body, "model", ""));
            if (body.has("authToken")) localLlm.setAuthToken(getStr(body, "authToken", ""));
            if (body.has("enabled")) localLlm.setEnabled(body.get("enabled").getAsBoolean());
            localLlm.persist();
            JsonObject out = localLlm.getStatus();
            out.addProperty("success", true);
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });

        app.post("/api/local-llm/test", ctx -> {
            if (!localLlm.isEnabled()) {
                ctx.status(400).result("{\"error\":\"Local LLM is disabled. Toggle it on first.\"}");
                ctx.contentType("application/json");
                return;
            }
            if (!localLlm.isUp()) {
                ctx.status(503).result("{\"error\":\"Local LLM unreachable at " + localLlm.getBaseUrl()
                        + ". Is the server running?\"}");
                ctx.contentType("application/json");
                return;
            }
            String reply = localLlm.testChat();
            JsonObject result = new JsonObject();
            if (reply.startsWith("Error:") || reply.startsWith("Sorry,")) {
                result.addProperty("error", reply);
                ctx.status(502);
            } else {
                result.addProperty("success", true);
                result.addProperty("reply", reply);
            }
            ctx.result(result.toString());
            ctx.contentType("application/json");
        });

        // ── Episodic memory (§6) ───────────────────────────
        // Store at ~/.sentient_memories.ndjson, retrieved per-turn and injected
        // into the system prompt as a "## Relevant memories" block.
        app.get("/api/memory", ctx -> {
            String q = ctx.queryParam("q");
            int limit = 200;
            try {
                String l = ctx.queryParam("limit");
                if (l != null && !l.isBlank()) limit = Math.min(1000, Math.max(1, Integer.parseInt(l)));
            } catch (NumberFormatException ignored) {}
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
            java.util.List<MemoryService.Entry> entries = (q != null && !q.isBlank())
                    ? memory.recall(q, limit)
                    : memory.all();
            int n = 0;
            for (MemoryService.Entry e : entries) {
                if (n++ >= limit) break;
                arr.add(memory.toJson(e));
            }
            JsonObject out = new JsonObject();
            out.add("entries", arr);
            out.addProperty("total", memory.size());
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });

        // Save a manually-asserted fact.
        app.post("/api/memory", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String content = getStr(body, "content", "").trim();
            if (content.isEmpty()) {
                ctx.status(400).result("{\"error\":\"'content' required\"}");
                return;
            }
            String namespace = getStr(body, "namespace", "fact");
            String role = getStr(body, "role", "fact");
            String source = getStr(body, "source", "manual");
            MemoryService.Entry e = memory.remember(namespace, role, content, source);
            JsonObject out = new JsonObject();
            out.addProperty("success", e != null);
            if (e != null) out.add("entry", memory.toJson(e));
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });

        // Delete a single memory by id.
        app.delete("/api/memory/{id}", ctx -> {
            boolean removed = memory.forgetById(ctx.pathParam("id"));
            JsonObject out = new JsonObject();
            out.addProperty("removed", removed);
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });

        // Forget every memory whose content matches a topic substring.
        app.post("/api/memory/forget", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String topic = getStr(body, "topic", "").trim();
            int n = memory.forgetByTopic(topic);
            JsonObject out = new JsonObject();
            out.addProperty("count", n);
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });

        // Nuke everything.
        app.post("/api/memory/purge", ctx -> {
            memory.purgeAll();
            ctx.result("{\"success\":true}");
            ctx.contentType("application/json");
        });

        // Preview the block that would be injected for a given query. Useful for
        // debugging "why did the model say X" — same retrieval logic as the chat path.
        app.get("/api/memory/preview", ctx -> {
            String q = ctx.queryParam("q");
            JsonObject out = new JsonObject();
            out.addProperty("block", memory.buildPromptBlock(q == null ? "" : q, 5));
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });

        // ── Knowledge graph (STRETCH §6, second half) ───────────
        // Structured (subject, predicate, object) facts distilled from memory and
        // injected into the chat prompt as a "## Known facts" block.
        app.get("/api/graph", ctx -> {
            String q = ctx.queryParam("q");
            int limit = 500;
            try {
                String l = ctx.queryParam("limit");
                if (l != null && !l.isBlank()) limit = Math.min(2000, Math.max(1, Integer.parseInt(l)));
            } catch (NumberFormatException ignored) {}
            java.util.List<com.sentient.service.KnowledgeGraphService.Triple> triples =
                    (q != null && !q.isBlank()) ? kg.query(q, limit) : kg.all();
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
            int n = 0;
            for (com.sentient.service.KnowledgeGraphService.Triple t : triples) {
                if (n++ >= limit) break;
                arr.add(kg.toJson(t));
            }
            JsonObject out = new JsonObject();
            out.add("triples", arr);
            out.addProperty("total", kg.size());
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });

        // Manually add one fact. Body: {subject, predicate, object}.
        app.post("/api/graph", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String s = getStr(body, "subject", "").trim();
            String p = getStr(body, "predicate", "").trim();
            String o = getStr(body, "object", "").trim();
            if (s.isEmpty() || p.isEmpty() || o.isEmpty()) {
                ctx.status(400).result("{\"error\":\"subject, predicate and object are all required\"}");
                return;
            }
            com.sentient.service.KnowledgeGraphService.Triple t = kg.add(s, p, o, "manual");
            JsonObject out = new JsonObject();
            out.addProperty("success", t != null);
            if (t != null) out.add("triple", kg.toJson(t));
            ctx.status(t != null ? 201 : 400).result(out.toString());
            ctx.contentType("application/json");
        });

        // Distil facts from text via the LLM. Body: {text?, maxMemories?}.
        // With no text, extracts from the most recent memories — the "build graph
        // from what I've told you" button. Runs on the same engine the chat uses.
        app.post("/api/graph/extract", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String text = getStr(body, "text", "").trim();
            String source = "manual";
            if (text.isEmpty()) {
                int maxMemories = Math.min(200, Math.max(1, getInt(body, "maxMemories", 40)));
                StringBuilder sb = new StringBuilder();
                int n = 0;
                for (MemoryService.Entry e : memory.all()) {
                    if (n++ >= maxMemories) break;
                    if (e.content != null && !e.content.isBlank()) {
                        sb.append(e.role == null ? "" : (e.role + ": ")).append(e.content).append("\n");
                    }
                }
                text = sb.toString().trim();
                source = "memory:auto";
            }
            if (text.isEmpty()) {
                ctx.result("{\"added\":0,\"total\":" + kg.size() + ",\"note\":\"nothing to extract from\"}");
                ctx.contentType("application/json");
                return;
            }
            try {
                // Deliberately synchronous: this is an explicit, user-initiated button
                // press (one LLM round-trip), so it blocks this one Jetty worker for the
                // call's duration rather than spinning up a background job. The UI shows
                // a "distilling…" state meanwhile; other requests use other workers.
                int added = kg.extractInto(text, source, this::agentComplete);
                JsonObject out = new JsonObject();
                out.addProperty("added", added);
                out.addProperty("total", kg.size());
                ctx.result(out.toString());
                ctx.contentType("application/json");
            } catch (Exception e) {
                // No engine reachable, or the call failed — report it instead of
                // a silent no-op so the UI can tell the user to configure an engine.
                ctx.status(503).result("{\"error\":" + gson.toJson(
                        e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + "}");
                ctx.contentType("application/json");
            }
        });

        // Delete a single fact by id.
        app.delete("/api/graph/{id}", ctx -> {
            boolean removed = kg.removeById(ctx.pathParam("id"));
            ctx.result("{\"removed\":" + removed + "}");
            ctx.contentType("application/json");
        });

        // Wipe the whole graph.
        app.post("/api/graph/purge", ctx -> {
            kg.purgeAll();
            ctx.result("{\"success\":true}");
            ctx.contentType("application/json");
        });

        // ── Long-running agents (STRETCH §5) ────────────────────
        // List every agent (newest first) as compact summaries for the cards.
        app.get("/api/agents", ctx -> {
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
            for (com.sentient.agent.AgentRecord r : agents.list()) arr.add(r.summaryJson());
            JsonObject out = new JsonObject();
            out.add("agents", arr);
            out.addProperty("engine", resolveAgentEngine());
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });

        // Create + start a new agent. Body: {goal, maxTokens?, maxSteps?, maxMinutes?, maxReviewRounds?}.
        app.post("/api/agents", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String goal = getStr(body, "goal", "").trim();
            if (goal.isEmpty()) {
                ctx.status(400).result("{\"error\":\"'goal' required\"}");
                return;
            }
            int maxMinutes = getInt(body, "maxMinutes", 0);
            long maxWall = maxMinutes > 0 ? (long) maxMinutes * 60_000L : 0L;
            com.sentient.agent.AgentRecord r = agents.create(
                    goal, getInt(body, "maxTokens", 0), getInt(body, "maxSteps", 0), maxWall,
                    getInt(body, "maxReviewRounds", -1));
            ctx.result(r.fullJson().toString());
            ctx.contentType("application/json");
        });

        // Full detail incl. steps, prompts, results, artefacts, event log.
        app.get("/api/agents/{id}", ctx -> {
            com.sentient.agent.AgentRecord r = agents.get(ctx.pathParam("id"));
            if (r == null) { ctx.status(404).result("{\"error\":\"not found\"}"); return; }
            ctx.result(r.fullJson().toString());
            ctx.contentType("application/json");
        });

        app.post("/api/agents/{id}/cancel", ctx -> {
            boolean ok = agents.cancel(ctx.pathParam("id"));
            ctx.result("{\"cancelled\":" + ok + "}");
            ctx.contentType("application/json");
        });

        app.post("/api/agents/{id}/resume", ctx -> {
            boolean ok = agents.resume(ctx.pathParam("id"));
            ctx.result("{\"resumed\":" + ok + "}");
            ctx.contentType("application/json");
        });

        app.delete("/api/agents/{id}", ctx -> {
            boolean ok = agents.delete(ctx.pathParam("id"));
            ctx.result("{\"deleted\":" + ok + "}");
            ctx.contentType("application/json");
        });

        // Raw artefact body (report.md / summary.md), served with its own mime.
        app.get("/api/agents/{id}/artefact/{name}", ctx -> {
            com.sentient.agent.AgentRecord r = agents.get(ctx.pathParam("id"));
            if (r == null) { ctx.status(404).result("not found"); return; }
            com.sentient.agent.AgentRecord.Artefact a = r.artefact(ctx.pathParam("name"));
            if (a == null) { ctx.status(404).result("no such artefact"); return; }
            ctx.contentType(a.mime == null || a.mime.isBlank() ? "text/plain" : a.mime);
            ctx.result(a.body == null ? "" : a.body);
        });

        // ── Devices (browser tabs / clients) ───────────────────
        app.get("/api/devices", ctx -> {
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
            for (JsonObject m : deviceMeta.values()) arr.add(m);
            ctx.json(arr);
        });

        // ── Privacy egress firewall (§15) ──────────────────────
        // Snapshot of every destination + the recent-call ring buffer.
        app.get("/api/egress", ctx -> {
            EgressClient ec = EgressClient.global();
            JsonObject root = ec.snapshot();
            com.google.gson.JsonArray logArr = new com.google.gson.JsonArray();
            int limit = 100;
            try {
                String l = ctx.queryParam("logLimit");
                if (l != null && !l.isBlank()) limit = Math.min(500, Math.max(1, Integer.parseInt(l)));
            } catch (NumberFormatException ignored) {}
            for (EgressClient.LogEntry e : ec.recentLog(limit)) logArr.add(ec.toJson(e));
            root.add("log", logArr);
            ctx.result(root.toString());
            ctx.contentType("application/json");
        });

        // Toggle a destination on/off.
        app.post("/api/egress/destination", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String id = getStr(body, "id", "").trim();
            if (id.isEmpty()) {
                ctx.status(400).result("{\"error\":\"'id' required\"}");
                return;
            }
            boolean allowed = body.has("allowed") && body.get("allowed").getAsBoolean();
            EgressClient.global().setAllowed(id, allowed);
            ctx.result(EgressClient.global().snapshot().toString());
            ctx.contentType("application/json");
        });

        // Panic toggle — flips global mode that blocks everything except local LLM.
        app.post("/api/egress/panic", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            boolean on = body.has("on") && body.get("on").getAsBoolean();
            EgressClient.global().setPanicMode(on);
            JsonObject info = new JsonObject();
            info.addProperty("type", "system");
            info.addProperty("text", on
                    ? "🔒 Privacy panic mode ON — only local destinations are reachable."
                    : "🔓 Privacy panic mode OFF.");
            broadcast(info);
            ctx.result(EgressClient.global().snapshot().toString());
            ctx.contentType("application/json");
        });

        // Wipe counters + log.
        app.post("/api/egress/clear", ctx -> {
            EgressClient.global().clearStats();
            ctx.result("{\"success\":true}");
            ctx.contentType("application/json");
        });

        // ── Credential vault (env vars + service logins) ───────
        // Every mutation broadcasts {type:"vault_updated"} so every connected
        // device knows to refetch — that's how "sync across instances" works.
        app.get("/api/vault/env", ctx -> {
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
            for (JsonObject o : vault.listEnvVars()) arr.add(o);
            ctx.json(arr);
        });
        app.post("/api/vault/env", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String name = getStr(body, "name", "").trim();
            String value = getStr(body, "value", "");
            if (name.isEmpty()) { ctx.status(400).result("{\"error\":\"'name' required\"}"); return; }
            vault.setEnvVar(name, value);
            broadcastVaultUpdated();
            ctx.status(200).result("{\"success\":true}");
        });
        app.delete("/api/vault/env/{name}", ctx -> {
            boolean removed = vault.removeEnvVar(ctx.pathParam("name"));
            if (removed) broadcastVaultUpdated();
            ctx.status(removed ? 200 : 404).result("{\"success\":" + removed + "}");
        });

        app.get("/api/vault/credentials", ctx -> {
            ctx.result(vault.listCredentialsMasked().toString());
            ctx.contentType("application/json");
        });
        app.post("/api/vault/credentials", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String name = getStr(body, "name", "").trim();
            if (name.isEmpty()) { ctx.status(400).result("{\"error\":\"'name' required\"}"); return; }
            // Pass null for password when the field is absent so existing password is preserved.
            String url = getStr(body, "url", "");
            String username = getStr(body, "username", "");
            String notes = getStr(body, "notes", "");
            String password = body.has("password") && !body.get("password").isJsonNull()
                    ? body.get("password").getAsString() : null;
            vault.setCredential(name, url, username, password, notes);
            broadcastVaultUpdated();
            ctx.status(200).result("{\"success\":true}");
        });
        app.delete("/api/vault/credentials/{name}", ctx -> {
            boolean removed = vault.removeCredential(ctx.pathParam("name"));
            if (removed) broadcastVaultUpdated();
            ctx.status(removed ? 200 : 404).result("{\"success\":" + removed + "}");
        });

        // Server-side "use credential": never returns the password as text to
        // the caller. Sends an autofill_request message to a chosen device.
        app.post("/api/vault/use", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String name = getStr(body, "name", "");
            String targetSession = getStr(body, "targetSessionId", "");
            JsonObject snap = vault.autofillSnapshot(name);
            if (snap == null) { ctx.status(404).result("{\"error\":\"unknown credential\"}"); return; }
            JsonObject msg = new JsonObject();
            msg.addProperty("type", "autofill_request");
            msg.addProperty("name", snap.get("name").getAsString());
            msg.addProperty("url", snap.get("url").getAsString());
            msg.addProperty("username", snap.get("username").getAsString());
            msg.addProperty("password", snap.get("password").getAsString());
            if (!targetSession.isEmpty()) sendToSession(targetSession, msg);
            else broadcast(msg);
            ctx.status(200).result("{\"success\":true}");
        });

        // ── Setup Wizard Endpoints ─────────────────────────────
        // First-run state snapshot — the UI uses this to decide whether to
        // auto-show the wizard.
        app.get("/api/setup/state", ctx -> {
            JsonObject s = setup.state();
            s.addProperty("authRequired", auth.isAuthRequired());
            ctx.result(s.toString());
            ctx.contentType("application/json");
        });

        // Probe every prerequisite at once. Cheap — used to gate "next step" in
        // the wizard.
        app.get("/api/setup/prereqs", ctx -> {
            ctx.result(setup.prereqs().toString());
            ctx.contentType("application/json");
        });

        // Read .env status (whether each whitelisted key is set). Never returns values.
        app.get("/api/setup/env", ctx -> {
            ctx.result(setup.envStatus().toString());
            ctx.contentType("application/json");
        });

        // Write a single whitelisted .env key.
        app.post("/api/setup/env", ctx -> {
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String name = getStr(body, "name", "").trim();
            String value = getStr(body, "value", "");
            if (name.isEmpty()) {
                ctx.status(400).result("{\"error\":\"'name' required\"}");
                return;
            }
            try {
                if (value.isEmpty()) setup.removeEnvValue(name);
                else setup.setEnvValue(name, value);
            } catch (IllegalArgumentException e) {
                ctx.status(400).result("{\"error\":\"" + e.getMessage().replace("\"", "'") + "\"}");
                return;
            } catch (Exception e) {
                ctx.status(500).result("{\"error\":\"" + e.getMessage().replace("\"", "'") + "\"}");
                return;
            }
            ctx.result("{\"success\":true}");
            ctx.contentType("application/json");
        });

        // Install OpenClaw. Streams progress over WS.
        app.post("/api/setup/install/openclaw", ctx -> {
            String jobId = startSetupJob("openclaw");
            setup.installOpenClaw(setupProgressSink(jobId));
            ctx.result("{\"success\":true,\"jobId\":\"" + jobId + "\"}");
            ctx.contentType("application/json");
        });

        // Start the OpenClaw gateway daemon.
        app.post("/api/setup/install/openclaw/start", ctx -> {
            String jobId = startSetupJob("openclaw_gateway");
            setup.startOpenClawGateway(setupProgressSink(jobId));
            ctx.result("{\"success\":true,\"jobId\":\"" + jobId + "\"}");
            ctx.contentType("application/json");
        });

        // Install Tailscale (Linux/macOS).
        app.post("/api/setup/install/tailscale", ctx -> {
            String jobId = startSetupJob("tailscale");
            setup.installTailscale(setupProgressSink(jobId));
            ctx.result("{\"success\":true,\"jobId\":\"" + jobId + "\"}");
            ctx.contentType("application/json");
        });

        // Run `tailscale up` to log in.
        app.post("/api/setup/install/tailscale/up", ctx -> {
            String jobId = startSetupJob("tailscale_up");
            setup.tailscaleUp(setupProgressSink(jobId));
            ctx.result("{\"success\":true,\"jobId\":\"" + jobId + "\"}");
            ctx.contentType("application/json");
        });

        // Download the Vosk wake-word model.
        app.post("/api/setup/install/vosk", ctx -> {
            String jobId = startSetupJob("vosk");
            setup.downloadVoskModel(setupProgressSink(jobId));
            ctx.result("{\"success\":true,\"jobId\":\"" + jobId + "\"}");
            ctx.contentType("application/json");
        });

        // Build + install the native helper for this OS.
        app.post("/api/setup/install/helper", ctx -> {
            String jobId = startSetupJob("helper");
            setup.installHelper(setupProgressSink(jobId));
            ctx.result("{\"success\":true,\"jobId\":\"" + jobId + "\"}");
            ctx.contentType("application/json");
        });

        // Mark setup complete — the wizard won't auto-show again.
        app.post("/api/setup/finish", ctx -> {
            setup.markComplete();
            ctx.result("{\"success\":true}");
            ctx.contentType("application/json");
        });

        // ── Tailscale (Funnel) Endpoints ───────────────────────
        app.get("/api/tailscale/status", ctx -> {
            ctx.result(tailscale.status(PORT).toString());
            ctx.contentType("application/json");
        });

        app.post("/api/tailscale/funnel", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject()
                    : gson.fromJson(ctx.body(), JsonObject.class);
            boolean enable = body.has("enable") && body.get("enable").getAsBoolean();
            JsonObject result = enable ? tailscale.enableFunnel(PORT) : tailscale.disableFunnel();
            int status = result.has("error") ? 500 : 200;
            ctx.status(status).result(result.toString());
            ctx.contentType("application/json");
        });

        // ── Mesh (STRETCH §9) Endpoints ─────────────────────────
        app.get("/api/mesh/info", ctx -> {
            ctx.result(mesh.infoJson().toString());
            ctx.contentType("application/json");
        });

        // Initiator: generate a 6-word pairing phrase that the joiner will
        // type on its side. Phrase expires in 60 s; pending state is
        // in-memory only.
        app.post("/api/mesh/pair/start", ctx -> {
            String phrase = mesh.generatePairingPhrase();
            JsonObject out = new JsonObject();
            out.addProperty("phrase", phrase);
            out.addProperty("expiresMs", System.currentTimeMillis()
                    + com.sentient.mesh.PeerRegistry.PAIRING_WINDOW_MS);
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });

        // Joiner: take a host:port + phrase, dial the initiator's
        // /mesh-sync, run the handshake, do one round of sync.
        app.post("/api/mesh/pair/redeem", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String host = getStr(body, "host", "").trim();
            String phrase = getStr(body, "phrase", "").trim();
            if (host.isEmpty() || phrase.isEmpty()) {
                ctx.status(400).result("{\"error\":\"host and phrase required\"}");
                ctx.contentType("application/json");
                return;
            }
            String url = host.startsWith("ws://") || host.startsWith("wss://")
                    ? (host.endsWith("/mesh-sync") ? host : host + "/mesh-sync")
                    : "ws://" + host + "/mesh-sync";
            try {
                com.sentient.mesh.MeshSyncClient client = new com.sentient.mesh.MeshSyncClient(
                        mesh, java.net.URI.create(url));
                com.sentient.mesh.MeshSyncClient.Result res = client.pairWith(phrase)
                        .get(30, java.util.concurrent.TimeUnit.SECONDS);
                JsonObject out = new JsonObject();
                out.addProperty("success", res.success);
                if (res.remoteMasterId != null) out.addProperty("peerMasterId", res.remoteMasterId);
                out.addProperty("opsReceived", res.opsReceived);
                out.addProperty("opsSent", res.opsSent);
                if (!res.success) {
                    out.addProperty("errorCode", res.errorCode == null ? "unknown" : res.errorCode);
                    out.addProperty("errorMessage", res.errorMessage == null ? "" : res.errorMessage);
                    ctx.status(400);
                }
                ctx.result(out.toString());
                ctx.contentType("application/json");
            } catch (Exception e) {
                ctx.status(500).result("{\"error\":\"" + (e.getMessage() == null ? "exception" : e.getMessage()).replace("\"", "'") + "\"}");
                ctx.contentType("application/json");
            }
        });

        // Trigger an authenticated re-sync with an already-paired peer
        // (using stored HMAC key). Returns op counts.
        app.post("/api/mesh/sync/{peerMasterId}", ctx -> {
            String peerId = ctx.pathParam("peerMasterId");
            com.sentient.mesh.PeerRegistry.Peer peer = mesh.registry().get(peerId);
            if (peer == null) {
                ctx.status(404).result("{\"error\":\"unknown peer\"}");
                return;
            }
            if (peer.url == null || peer.url.isEmpty()) {
                ctx.status(400).result("{\"error\":\"peer has no stored url\"}");
                return;
            }
            try {
                com.sentient.mesh.MeshSyncClient client = new com.sentient.mesh.MeshSyncClient(
                        mesh, java.net.URI.create(peer.url));
                com.sentient.mesh.MeshSyncClient.Result res = client.connectAuthenticated(peerId)
                        .get(30, java.util.concurrent.TimeUnit.SECONDS);
                JsonObject out = new JsonObject();
                out.addProperty("success", res.success);
                out.addProperty("opsReceived", res.opsReceived);
                out.addProperty("opsSent", res.opsSent);
                if (!res.success) {
                    out.addProperty("errorCode", res.errorCode == null ? "unknown" : res.errorCode);
                    out.addProperty("errorMessage", res.errorMessage == null ? "" : res.errorMessage);
                    ctx.status(400);
                }
                ctx.result(out.toString());
                ctx.contentType("application/json");
            } catch (Exception e) {
                ctx.status(500).result("{\"error\":\"" + (e.getMessage() == null ? "exception" : e.getMessage()).replace("\"", "'") + "\"}");
            }
        });

        // Remove a peer.
        app.delete("/api/mesh/peers/{peerMasterId}", ctx -> {
            String peerId = ctx.pathParam("peerMasterId");
            boolean removed = mesh.registry().remove(peerId);
            JsonObject out = new JsonObject();
            out.addProperty("success", removed);
            ctx.status(removed ? 200 : 404).result(out.toString());
            ctx.contentType("application/json");
        });

        // ── Presence (STRETCH §1) Endpoints ─────────────────
        app.get("/api/presence", ctx -> {
            JsonObject o = presence.toJson();
            o.addProperty("summary", presence.systemPromptLine());
            ctx.result(o.toString()); ctx.contentType("application/json");
        });
        app.put("/api/presence", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String deviceId = getStr(body, "deviceId", "");
            String person = getStr(body, "person", "");
            String room = getStr(body, "room", "");
            if (deviceId.isEmpty()) {
                ctx.status(400).result("{\"error\":\"deviceId required\"}");
                return;
            }
            presence.setManual(deviceId, person, room);
            ctx.result(presence.toJson().toString());
            ctx.contentType("application/json");
        });
        app.delete("/api/presence/{deviceId}", ctx -> {
            presence.onDeviceDisconnected(ctx.pathParam("deviceId"));
            ctx.result("{\"success\":true}"); ctx.contentType("application/json");
        });

        // ── Flashcards (STRETCH §12) Endpoints ──────────────
        app.get("/api/cards", ctx -> {
            JsonObject out = new JsonObject();
            JsonArray arr = new JsonArray();
            for (com.sentient.service.FlashcardService.Card c : cards.all()) arr.add(c.toJson());
            out.add("cards", arr);
            for (java.util.Map.Entry<String, Object> e : cards.diagnostics().entrySet()) {
                Object v = e.getValue();
                if (v instanceof Number n) out.addProperty(e.getKey(), n);
                else out.addProperty(e.getKey(), v == null ? "" : v.toString());
            }
            ctx.result(out.toString()); ctx.contentType("application/json");
        });
        app.get("/api/cards/due", ctx -> {
            JsonObject out = new JsonObject();
            JsonArray arr = new JsonArray();
            for (com.sentient.service.FlashcardService.Card c : cards.dueToday()) arr.add(c.toJson());
            out.add("cards", arr);
            out.addProperty("count", arr.size());
            ctx.result(out.toString()); ctx.contentType("application/json");
        });
        app.get("/api/cards/decks", ctx -> {
            JsonObject out = new JsonObject();
            JsonArray arr = new JsonArray();
            for (String d : cards.deckNames()) arr.add(d);
            out.add("decks", arr);
            ctx.result(out.toString()); ctx.contentType("application/json");
        });
        app.post("/api/cards", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String front = getStr(body, "front", "").trim();
            String back = getStr(body, "back", "").trim();
            String deck = getStr(body, "deck", "default");
            String source = getStr(body, "source", "");
            if (front.isEmpty() || back.isEmpty()) {
                ctx.status(400).result("{\"error\":\"front and back required\"}");
                return;
            }
            com.sentient.service.FlashcardService.Card c = cards.add(front, back, deck, source);
            ctx.status(201).result(c.toJson().toString());
            ctx.contentType("application/json");
        });
        app.delete("/api/cards/{id}", ctx -> {
            boolean ok = cards.remove(ctx.pathParam("id"));
            ctx.status(ok ? 200 : 404).result("{\"success\":" + ok + "}");
            ctx.contentType("application/json");
        });
        app.post("/api/cards/{id}/review", ctx -> {
            String id = ctx.pathParam("id");
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            int quality = body.has("quality") ? body.get("quality").getAsInt() : 3;
            com.sentient.service.FlashcardService.Card c = cards.review(id, quality);
            if (c == null) {
                ctx.status(404).result("{\"error\":\"unknown card\"}");
                return;
            }
            ctx.result(c.toJson().toString()); ctx.contentType("application/json");
        });

        // ── Home Assistant (STRETCH §8) Endpoints ───────────
        app.get("/api/homeassistant/config", ctx -> {
            ctx.result(homeAssistant.publicConfig().toString());
            ctx.contentType("application/json");
        });
        app.put("/api/homeassistant/config", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String url = body.has("baseUrl") ? body.get("baseUrl").getAsString() : null;
            String tok = body.has("token") ? body.get("token").getAsString() : null;
            homeAssistant.setConfig(url, tok);
            ctx.result(homeAssistant.publicConfig().toString());
            ctx.contentType("application/json");
        });
        app.delete("/api/homeassistant/config", ctx -> {
            homeAssistant.clear();
            ctx.result("{\"success\":true}");
            ctx.contentType("application/json");
        });
        app.get("/api/homeassistant/ping", ctx -> {
            ctx.result(homeAssistant.ping().toString());
            ctx.contentType("application/json");
        });
        app.get("/api/homeassistant/devices", ctx -> {
            try {
                JsonObject out = new JsonObject();
                JsonArray arr = new JsonArray();
                for (JsonObject d : homeAssistant.listDevices()) arr.add(d);
                out.add("devices", arr);
                out.addProperty("count", arr.size());
                ctx.result(out.toString());
                ctx.contentType("application/json");
            } catch (Exception e) {
                ctx.status(500).result("{\"error\":\""
                        + (e.getMessage() == null ? "exception" : e.getMessage()).replace("\"", "'") + "\"}");
                ctx.contentType("application/json");
            }
        });
        app.post("/api/homeassistant/call", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String entityId = getStr(body, "entity_id", "");
            String action = getStr(body, "action", "");
            JsonObject args = body.has("args") && body.get("args").isJsonObject()
                    ? body.getAsJsonObject("args")
                    : new JsonObject();
            if (body.has("confirmed")) args.addProperty("confirmed", body.get("confirmed").getAsBoolean());
            try {
                JsonObject result = homeAssistant.callService(entityId, action, args);
                int status = result.has("success") && result.get("success").getAsBoolean() ? 200 : 400;
                ctx.status(status).result(result.toString());
                ctx.contentType("application/json");
            } catch (Exception e) {
                ctx.status(500).result("{\"error\":\""
                        + (e.getMessage() == null ? "exception" : e.getMessage()).replace("\"", "'") + "\"}");
                ctx.contentType("application/json");
            }
        });

        // ── Briefings (STRETCH §7) Endpoints ────────────────
        app.get("/api/briefings", ctx -> {
            JsonObject out = new JsonObject();
            JsonArray arr = new JsonArray();
            for (com.sentient.service.BriefingService.Briefing b : briefings.list()) {
                arr.add(b.toJson());
            }
            out.add("briefings", arr);
            out.addProperty("quietStart", briefings.quietStart());
            out.addProperty("quietEnd", briefings.quietEnd());
            ctx.result(out.toString()); ctx.contentType("application/json");
        });
        app.post("/api/briefings", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            String name = getStr(body, "name", "Briefing");
            String time = getStr(body, "time", "07:30");
            String template = getStr(body, "template", "Hello {{username}}.");
            java.util.Set<java.time.DayOfWeek> days = new java.util.LinkedHashSet<>();
            if (body.has("days") && body.get("days").isJsonArray()) {
                for (var el : body.getAsJsonArray("days")) {
                    try { days.add(java.time.DayOfWeek.valueOf(el.getAsString().toUpperCase())); }
                    catch (Exception ignored) {}
                }
            }
            com.sentient.service.BriefingService.Briefing b = briefings.add(name, time, days, template);
            ctx.status(201).result(b.toJson().toString()); ctx.contentType("application/json");
        });
        app.put("/api/briefings/{id}", ctx -> {
            String id = ctx.pathParam("id");
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            java.util.Set<java.time.DayOfWeek> days = null;
            if (body.has("days") && body.get("days").isJsonArray()) {
                days = new java.util.LinkedHashSet<>();
                for (var el : body.getAsJsonArray("days")) {
                    try { days.add(java.time.DayOfWeek.valueOf(el.getAsString().toUpperCase())); }
                    catch (Exception ignored) {}
                }
            }
            boolean ok = briefings.update(id,
                    body.has("name") ? body.get("name").getAsString() : null,
                    body.has("time") ? body.get("time").getAsString() : null,
                    days,
                    body.has("template") ? body.get("template").getAsString() : null,
                    body.has("enabled") ? body.get("enabled").getAsBoolean() : null);
            ctx.status(ok ? 200 : 404).result("{\"success\":" + ok + "}");
            ctx.contentType("application/json");
        });
        app.delete("/api/briefings/{id}", ctx -> {
            String id = ctx.pathParam("id");
            boolean ok = briefings.remove(id);
            ctx.status(ok ? 200 : 404).result("{\"success\":" + ok + "}");
            ctx.contentType("application/json");
        });
        app.post("/api/briefings/{id}/preview", ctx -> {
            String id = ctx.pathParam("id");
            boolean ok = briefings.firePreview(id);
            ctx.status(ok ? 200 : 404).result("{\"success\":" + ok + "}");
            ctx.contentType("application/json");
        });
        app.put("/api/briefings/quiet", ctx -> {
            JsonObject body = ctx.body() == null || ctx.body().isBlank()
                    ? new JsonObject() : gson.fromJson(ctx.body(), JsonObject.class);
            briefings.setQuietHours(getStr(body, "start", "23:00"), getStr(body, "end", "07:00"));
            ctx.result("{\"success\":true,\"start\":\"" + briefings.quietStart()
                    + "\",\"end\":\"" + briefings.quietEnd() + "\"}");
            ctx.contentType("application/json");
        });

        // ── Insights (STRETCH §7 read side) ─────────────────
        // Pure-statistics week-at-a-glance; cached 60s inside the service so
        // the dashboard can poll without hammering the NDJSON reads.
        app.get("/api/insights", ctx -> {
            int days = 7;
            String q = ctx.queryParam("days");
            if (q != null && !q.isBlank()) {
                try { days = Integer.parseInt(q.trim()); }
                catch (NumberFormatException ignored) {}
            }
            // compute() clamps to 1..31.
            ctx.result(insights.compute(days).toString());
            ctx.contentType("application/json");
        });

        // ── Chat-graph (STRETCH §14) Endpoints ──────────────
        // List every node (small responses; we don't paginate yet — this
        // file is one user's lifetime of chat, small enough to fit).
        app.get("/api/chat/graph", ctx -> {
            JsonObject out = new JsonObject();
            JsonArray arr = new JsonArray();
            for (JsonObject n : chatGraph.all()) arr.add(n);
            out.add("nodes", arr);
            for (java.util.Map.Entry<String, Object> e : chatGraph.diagnostics().entrySet()) {
                Object v = e.getValue();
                if (v instanceof Number n) out.addProperty(e.getKey(), n);
                else out.addProperty(e.getKey(), v == null ? "" : v.toString());
            }
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });
        // Audit a single node — node body + full path from root.
        app.get("/api/chat/graph/audit/{id}", ctx -> {
            String id = ctx.pathParam("id");
            JsonObject node = chatGraph.get(id);
            if (node == null) {
                ctx.status(404).result("{\"error\":\"unknown node\"}");
                return;
            }
            JsonObject out = new JsonObject();
            out.add("node", node);
            JsonArray path = new JsonArray();
            for (JsonObject n : chatGraph.pathToHead(id)) path.add(n);
            out.add("path", path);
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });
        // Branch from a node: set this session's head to that node, so the
        // next chat turn forks from there instead of the current leaf.
        app.post("/api/chat/graph/branch/{id}", ctx -> {
            String id = ctx.pathParam("id");
            String sid = currentSessionId.isEmpty() ? "default" : currentSessionId;
            boolean ok = chatGraph.setHead(sid, id);
            JsonObject out = new JsonObject();
            out.addProperty("success", ok);
            out.addProperty("head", chatGraph.headFor(sid));
            ctx.status(ok ? 200 : 404).result(out.toString());
            ctx.contentType("application/json");
        });

        // Phase 4: list mDNS-discovered masters on the LAN. The UI's
        // "DISCOVERED" section refreshes this and offers one-click PAIR.
        app.get("/api/mesh/discovered", ctx -> {
            JsonObject out = new JsonObject();
            JsonArray arr = new JsonArray();
            com.sentient.mesh.MeshDiscovery disc = mesh.discovery();
            if (disc != null) {
                for (com.sentient.mesh.MeshDiscovery.Discovered d : disc.snapshot()) {
                    // Skip peers we've already paired with — UI shows them in
                    // the paired list with a live/offline dot instead.
                    if (d.masterId != null && !d.masterId.isEmpty()
                            && mesh.registry().get(d.masterId) != null) {
                        continue;
                    }
                    JsonObject o = new JsonObject();
                    o.addProperty("masterId", d.masterId);
                    o.addProperty("name", d.name);
                    o.addProperty("host", d.host);
                    o.addProperty("port", d.port);
                    o.addProperty("lastSeenMs", d.lastSeenMs);
                    o.addProperty("wsUrl", d.wsUrl);
                    arr.add(o);
                }
                out.addProperty("running", disc.isRunning());
                if (disc.lastError() != null) out.addProperty("error", disc.lastError());
            } else {
                out.addProperty("running", false);
                out.addProperty("error", "discovery not initialised");
            }
            out.add("discovered", arr);
            ctx.result(out.toString());
            ctx.contentType("application/json");
        });

        // Update event
        app.put("/api/calendar/events/{id}", ctx -> {
            String id = ctx.pathParam("id");
            JsonObject body = gson.fromJson(ctx.body(), JsonObject.class);
            String title = body.has("title") ? body.get("title").getAsString() : null;
            String desc = body.has("description") ? body.get("description").getAsString() : null;
            String start = body.has("start") ? body.get("start").getAsString() : null;
            String end = body.has("end") ? body.get("end").getAsString() : start;

            // In local list?
            ProfileManager.EventItem ev = ProfileManager.getInstance().getUserProfile().events.stream()
                    .filter(e -> e.id.equals(id)).findFirst().orElse(null);

            if (ev != null) {
                if (title != null)
                    ev.title = title;
                if (desc != null)
                    ev.description = desc;
                if (start != null) {
                    ev.start = start;
                    ev.allDay = start.length() <= 10;
                }
                if (end != null)
                    ev.end = end;
                ProfileManager.getInstance().saveProfile();
                ctx.status(200).result("{\"success\":true}");
            } else if (googleCalendar.isAuthenticated()) {
                try {
                    JsonObject result = googleCalendar.updateEvent(id, title, desc, start, end).get();
                    int status = result.has("error") ? 500 : 200;
                    ctx.status(status).result(result.toString());
                    ctx.contentType("application/json");
                } catch (Exception e) {
                    ctx.status(500).result("{\"error\":\"" + e.getMessage() + "\"}");
                }
            } else {
                ctx.status(404).result("{\"error\":\"Event not found\"}");
            }
        });
    }

    // ── Listener (Voice) ────────────────────────────────

    private void initListener() {
        try {
            listener = new Listener();
            listener.setCallback(new Listener.ListenerCallback() {
                @Override
                public void onPartialResult(String text) {
                    JsonObject msg = new JsonObject();
                    msg.addProperty("type", "voice_partial");
                    msg.addProperty("text", text);
                    broadcast(msg);
                }

                @Override
                public void onFinalResult(String text) {
                    JsonObject msg = new JsonObject();
                    msg.addProperty("type", "voice_final");
                    msg.addProperty("text", text);
                    broadcast(msg);
                    // Auto-send as chat
                    handleChat(text);
                }

                @Override
                public void onListeningStateChanged(boolean listening) {
                    JsonObject msg = new JsonObject();
                    msg.addProperty("type", "voice_state");
                    msg.addProperty("listening", listening);
                    broadcast(msg);
                }
            });
            listener.start();
            System.out.println("[WebServer] Listener started.");
        } catch (Throwable e) {
            System.err.println("[WebServer] Could not start Listener: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /** Read OpenClaw's config at startup so chats use the saved provider/model/token. */
    private void hydrateOpenClawFromConfig() {
        try {
            JsonObject cfg = openClawConfig.loadConfig();
            if (cfg.has("gateway") && cfg.get("gateway").isJsonObject()) {
                JsonObject gw = cfg.getAsJsonObject("gateway");
                if (gw.has("defaultModel")) openClaw.setDefaultModel(gw.get("defaultModel").getAsString());
                if (gw.has("auth") && gw.get("auth").isJsonObject()) {
                    JsonObject auth = gw.getAsJsonObject("auth");
                    if (auth.has("token")) openClaw.setAuthToken(auth.get("token").getAsString());
                }
                if (gw.has("port")) {
                    int port = gw.get("port").getAsInt();
                    openClaw.setBaseUrl("http://127.0.0.1:" + port);
                }
            }
        } catch (Exception e) {
            System.err.println("[WebServer] Could not hydrate OpenClaw config: " + e.getMessage());
        }
    }

    /**
     * Fire-and-forget single-task push to Google. No-ops when Google Tasks is
     * not authenticated. Mutates the local TaskItem on success to record IDs.
     */
    private void pushTaskToGoogle(String listName, ProfileManager.TaskItem task) {
        if (!googleTasks.isAuthenticated() || task == null || task.title == null || task.title.isBlank()) return;
        googleTasks.pushSingleTask(listName, task).thenAccept(ok -> {
            if (!ok) System.err.println("[WebServer] pushTaskToGoogle failed for '" + task.title + "' in " + listName);
        });
    }

    /** Fire-and-forget single-task delete on Google. No-op when not authenticated. */
    private void deleteTaskOnGoogle(String listName, ProfileManager.TaskItem task) {
        if (!googleTasks.isAuthenticated() || task == null || task.title == null || task.title.isBlank()) return;
        googleTasks.deleteSingleTask(listName, task).thenAccept(ok -> {
            if (!ok) System.err.println("[WebServer] deleteTaskOnGoogle failed for '" + task.title + "' in " + listName);
        });
    }

    private static String getStr(JsonObject obj, String key, String def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try { return obj.get(key).getAsString(); } catch (Exception e) { return def; }
    }

    private static int getInt(JsonObject obj, String key, int def) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return def;
        try { return obj.get(key).getAsInt(); } catch (Exception e) { return def; }
    }

    // ── Broadcast to all WS clients ─────────────────────

    /**
     * Monotonic per-master broadcast sequence. Increments on every {@link #broadcast}
     * call. Browsers use this in combination with {@code origin_master_id} to dedupe
     * messages when they're connected to multiple masters during Phase 3 failover.
     */
    private final java.util.concurrent.atomic.AtomicLong broadcastSeq =
            new java.util.concurrent.atomic.AtomicLong(0);

    private void broadcast(JsonObject msg) {
        // Phase 2 footprint: every browser-bound broadcast carries the origin
        // master id + a per-master seq. Phase 3 uses these to dedupe when a
        // browser is briefly connected to two paired masters.
        if (msg != null && !msg.has("origin_master_id")) {
            msg.addProperty("origin_master_id", mesh.masterId());
        }
        if (msg != null && !msg.has("origin_seq")) {
            msg.addProperty("origin_seq", broadcastSeq.incrementAndGet());
        }
        // STRETCH §7: record everything to the durable event log so the
        // briefing engine has a training corpus.
        if (msg != null && msg.has("type") && eventLog != null) {
            try {
                String t = msg.get("type").getAsString();
                eventLog.log(t, msg);
            } catch (Exception ignored) {}
        }
        String json = msg.toString();
        clients.removeIf(ctx -> {
            try {
                ctx.send(json);
                return false;
            } catch (Exception e) {
                return true; // remove dead connections
            }
        });
    }
}
