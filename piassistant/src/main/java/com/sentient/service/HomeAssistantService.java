package com.sentient.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * STRETCH §8: Home Assistant integration.
 *
 * <p>Talks to a self-hosted Home Assistant instance over its REST API
 * ({@code GET /api/states}, {@code POST /api/services/{domain}/{service}})
 * using a long-lived access token. Per-master: config + token live in
 * {@code ~/.sentient_homeassistant.json} (file mode 0600) and never
 * replicate via the mesh.
 *
 * <p>The LLM command path emits {@code [CMD:DEVICE:<entity_id>:<action>:<arg>]}
 * tags. {@link WebServer} parses those and calls
 * {@link #callService(String, String, JsonObject)} on this service.
 *
 * <p>Safety rails: locks, garage doors, and alarms ({@link #PROTECTED_DOMAINS})
 * refuse to execute without the explicit {@code confirmed=true} flag in the
 * call args. The UI sets that flag after a voice-match or password gate.
 *
 * <p>Every outbound HTTP call is routed through {@link EgressClient} with
 * destination {@code "home_assistant"}, so it's visible + togglable in the
 * Privacy tab and respects panic mode.
 */
public final class HomeAssistantService {

    /** Domains that require explicit confirmation before any service call. */
    public static final Set<String> PROTECTED_DOMAINS = new LinkedHashSet<>(java.util.List.of(
            "lock", "cover", "alarm_control_panel"));

    private static final Path CONFIG_FILE = Paths.get(
            System.getProperty("user.home"), ".sentient_homeassistant.json");

    private final Path file;
    private final HttpClient http;

    private volatile String baseUrl = "";
    private volatile String token = "";

    public HomeAssistantService() { this(CONFIG_FILE); }
    public HomeAssistantService(Path file) {
        this.file = file;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        load();
    }

    public String baseUrl() { return baseUrl; }
    /** Whether the integration is fully configured (url + token both set). */
    public boolean isConfigured() {
        return baseUrl != null && !baseUrl.isEmpty() && token != null && !token.isEmpty();
    }

    /** Public-safe config snapshot: URL but not the token. */
    public JsonObject publicConfig() {
        JsonObject o = new JsonObject();
        o.addProperty("baseUrl", baseUrl == null ? "" : baseUrl);
        o.addProperty("hasToken", token != null && !token.isEmpty());
        o.addProperty("configured", isConfigured());
        return o;
    }

    public synchronized void setConfig(String url, String tokenOrNullIfUnchanged) {
        if (url != null) {
            // Strip trailing slashes so callers don't end up with //api/states.
            String trimmed = url.trim();
            while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
            this.baseUrl = trimmed;
        }
        if (tokenOrNullIfUnchanged != null && !tokenOrNullIfUnchanged.isEmpty()) {
            this.token = tokenOrNullIfUnchanged;
        }
        persist();
    }

    public synchronized void clear() {
        this.baseUrl = "";
        this.token = "";
        try { Files.deleteIfExists(file); } catch (IOException ignored) {}
    }

    /**
     * Quick ping — calls {@code GET /api/} and reports status. Used by the
     * Settings panel's "TEST" button.
     */
    public JsonObject ping() {
        JsonObject out = new JsonObject();
        if (!isConfigured()) {
            out.addProperty("ok", false);
            out.addProperty("error", "url or token missing");
            return out;
        }
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/"))
                    .header("Authorization", "Bearer " + token)
                    .GET().build();
            HttpResponse<String> resp = EgressClient.global().send(
                    http, req, HttpResponse.BodyHandlers.ofString(),
                    "home_assistant", "ha_ping",
                    java.util.Set.of(EgressClient.DataClass.TELEMETRY));
            out.addProperty("ok", resp.statusCode() == 200);
            out.addProperty("status", resp.statusCode());
            try {
                JsonObject body = JsonParser.parseString(resp.body()).getAsJsonObject();
                if (body.has("message")) out.addProperty("message", body.get("message").getAsString());
            } catch (Exception ignored) {}
        } catch (Exception e) {
            out.addProperty("ok", false);
            out.addProperty("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        return out;
    }

    /**
     * List devices known to HA. Returns a slimmed-down public-safe view
     * (entity_id, friendly_name, state, domain).
     */
    public List<JsonObject> listDevices() throws IOException, InterruptedException {
        if (!isConfigured()) throw new IOException("home assistant not configured");
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/states"))
                .header("Authorization", "Bearer " + token)
                .GET().build();
        HttpResponse<String> resp = EgressClient.global().send(
                http, req, HttpResponse.BodyHandlers.ofString(),
                "home_assistant", "ha_list_states",
                java.util.Set.of(EgressClient.DataClass.TELEMETRY));
        if (resp.statusCode() != 200) {
            throw new IOException("HA list_states HTTP " + resp.statusCode());
        }
        JsonArray arr = JsonParser.parseString(resp.body()).getAsJsonArray();
        List<JsonObject> out = new ArrayList<>(arr.size());
        for (JsonElement el : arr) {
            JsonObject src = el.getAsJsonObject();
            String entity = src.has("entity_id") ? src.get("entity_id").getAsString() : "";
            if (entity.isEmpty()) continue;
            JsonObject row = new JsonObject();
            row.addProperty("entity_id", entity);
            row.addProperty("state", src.has("state") ? src.get("state").getAsString() : "");
            row.addProperty("domain", domainOf(entity));
            JsonObject attrs = src.has("attributes") && src.get("attributes").isJsonObject()
                    ? src.getAsJsonObject("attributes") : null;
            if (attrs != null) {
                if (attrs.has("friendly_name"))
                    row.addProperty("name", attrs.get("friendly_name").getAsString());
                if (attrs.has("device_class"))
                    row.addProperty("device_class", attrs.get("device_class").getAsString());
                if (attrs.has("supported_color_modes"))
                    row.add("supported_color_modes", attrs.get("supported_color_modes"));
            }
            out.add(row);
        }
        // Sort: domain then entity_id alphabetically.
        out.sort((a, b) -> {
            String da = a.get("domain").getAsString();
            String db = b.get("domain").getAsString();
            int c = da.compareTo(db);
            if (c != 0) return c;
            return a.get("entity_id").getAsString().compareTo(b.get("entity_id").getAsString());
        });
        return out;
    }

    /**
     * Call a service. Returns the raw HA response payload, plus a derived
     * {@code success} boolean. The {@code args} map is sent as the service
     * data (HA convention).
     */
    public JsonObject callService(String entityId, String action, JsonObject args)
            throws IOException, InterruptedException {
        if (!isConfigured()) throw new IOException("home assistant not configured");
        if (entityId == null || entityId.isEmpty()) throw new IllegalArgumentException("entity_id required");
        if (action == null || action.isEmpty()) throw new IllegalArgumentException("action required");

        String domain = domainOf(entityId);
        // Map "on"/"off" → standard HA service names.
        String service = mapServiceName(domain, action);
        if (PROTECTED_DOMAINS.contains(domain)) {
            boolean confirmed = args != null && args.has("confirmed") && args.get("confirmed").getAsBoolean();
            if (!confirmed) {
                JsonObject err = new JsonObject();
                err.addProperty("success", false);
                err.addProperty("error", "confirmation required for " + domain);
                return err;
            }
        }

        JsonObject body = args == null ? new JsonObject() : deepCopy(args);
        body.remove("confirmed");
        body.addProperty("entity_id", entityId);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/services/" + domain + "/" + service))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        HttpResponse<String> resp = EgressClient.global().send(
                http, req, HttpResponse.BodyHandlers.ofString(),
                "home_assistant", "ha_call:" + domain + "." + service,
                java.util.Set.of(EgressClient.DataClass.TELEMETRY));
        JsonObject out = new JsonObject();
        out.addProperty("success", resp.statusCode() / 100 == 2);
        out.addProperty("status", resp.statusCode());
        out.addProperty("domain", domain);
        out.addProperty("service", service);
        out.addProperty("entity_id", entityId);
        try {
            JsonElement raw = JsonParser.parseString(resp.body());
            if (raw.isJsonArray()) out.add("affected", raw);
            else if (raw.isJsonObject()) out.add("response", raw);
        } catch (Exception ignored) {}
        return out;
    }

    static String mapServiceName(String domain, String action) {
        String a = action.toLowerCase().trim();
        // Friendly aliases → canonical HA service names.
        switch (a) {
            case "on": case "turn_on": case "activate":   return "turn_on";
            case "off": case "turn_off": case "deactivate": return "turn_off";
            case "toggle":                                 return "toggle";
            case "dim":                                    return "turn_on"; // brightness is an arg
            case "lock":                                   return "lock";
            case "unlock":                                 return "unlock";
            case "open":                                   return "open_cover";
            case "close":                                  return "close_cover";
            default:                                       return a; // pass-through
        }
    }

    static String domainOf(String entityId) {
        int dot = entityId.indexOf('.');
        return dot < 0 ? "switch" : entityId.substring(0, dot);
    }

    private static JsonObject deepCopy(JsonObject src) {
        return JsonParser.parseString(src.toString()).getAsJsonObject();
    }

    // ── Persistence ─────────────────────────────────────

    private synchronized void load() {
        if (!Files.exists(file)) return;
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) return;
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            if (root.has("baseUrl")) baseUrl = root.get("baseUrl").getAsString();
            if (root.has("token")) token = root.get("token").getAsString();
        } catch (Exception e) {
            System.err.println("[HomeAssistantService] load failed: " + e.getMessage());
        }
    }

    private synchronized void persist() {
        try {
            JsonObject root = new JsonObject();
            root.addProperty("baseUrl", baseUrl == null ? "" : baseUrl);
            root.addProperty("token", token == null ? "" : token);
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(file, root.toString(), StandardCharsets.UTF_8);
            try { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")); }
            catch (Exception ignored) {}
        } catch (IOException e) {
            System.err.println("[HomeAssistantService] persist failed: " + e.getMessage());
        }
    }
}
