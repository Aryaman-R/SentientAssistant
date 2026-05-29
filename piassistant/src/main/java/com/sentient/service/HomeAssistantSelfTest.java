package com.sentient.service;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Self-test for STRETCH §8 Home Assistant integration. Pure logic tests
 * that don't need a real HA — they only exercise the parts that don't
 * actually call out to the network (config round-trip, service-name mapping,
 * protected-domain confirmation, public-safe config snapshot).
 *
 * <p>Network-bound functions ({@code ping}, {@code listDevices}, {@code callService})
 * are exercised manually with a real HA instance.
 */
public final class HomeAssistantSelfTest {
    public static void main(String[] args) throws Exception {
        try {
            testConfigRoundTrip();
            testPublicConfigHidesToken();
            testServiceNameMapping();
            testProtectedDomainRequiresConfirm();
            System.out.println("[HomeAssistantSelfTest] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[HomeAssistantSelfTest] FAILED: " + ae.getMessage());
            ae.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void testConfigRoundTrip() throws IOException {
        Path tmp = Files.createTempFile("ha-", ".json");
        Files.deleteIfExists(tmp);
        HomeAssistantService a = new HomeAssistantService(tmp);
        a.setConfig("http://192.168.1.42:8123", "ha-tok-not-real-1");
        // Trailing slashes get stripped.
        a.setConfig("http://192.168.1.42:8123////", null);
        require("http://192.168.1.42:8123".equals(a.baseUrl()), "trailing slashes stripped");
        HomeAssistantService a2 = new HomeAssistantService(tmp);
        require(a2.isConfigured(), "config persists across instances");
        require("http://192.168.1.42:8123".equals(a2.baseUrl()), "baseUrl reloaded");
        Files.deleteIfExists(tmp);
    }

    private static void testPublicConfigHidesToken() throws IOException {
        Path tmp = Files.createTempFile("ha-", ".json");
        Files.deleteIfExists(tmp);
        HomeAssistantService a = new HomeAssistantService(tmp);
        a.setConfig("http://h", "secret-do-not-leak");
        JsonObject pub = a.publicConfig();
        require(!pub.toString().contains("secret-do-not-leak"), "token never appears in publicConfig");
        require(pub.has("hasToken") && pub.get("hasToken").getAsBoolean(), "hasToken flag set");
        Files.deleteIfExists(tmp);
    }

    private static void testServiceNameMapping() {
        require("turn_on".equals(HomeAssistantService.mapServiceName("light", "on")), "on → turn_on");
        require("turn_off".equals(HomeAssistantService.mapServiceName("light", "off")), "off → turn_off");
        require("turn_on".equals(HomeAssistantService.mapServiceName("light", "dim")), "dim → turn_on");
        require("toggle".equals(HomeAssistantService.mapServiceName("light", "toggle")), "toggle pass");
        require("lock".equals(HomeAssistantService.mapServiceName("lock", "lock")), "lock pass");
        require("open_cover".equals(HomeAssistantService.mapServiceName("cover", "open")), "open → open_cover");
        require("set_temperature".equals(HomeAssistantService.mapServiceName("climate", "set_temperature")),
                "unmapped action passes through");
    }

    private static void testProtectedDomainRequiresConfirm() throws Exception {
        Path tmp = Files.createTempFile("ha-", ".json");
        Files.deleteIfExists(tmp);
        HomeAssistantService a = new HomeAssistantService(tmp);
        a.setConfig("http://localhost:1", "token");
        JsonObject args = new JsonObject();
        // No confirmed flag → must refuse.
        JsonObject result = a.callService("lock.front_door", "unlock", args);
        require(result.has("success") && !result.get("success").getAsBoolean(),
                "protected domain refused without confirmation");
        require(result.has("error") && result.get("error").getAsString().contains("confirmation"),
                "error mentions confirmation");
        // Domain detection.
        require("lock".equals(HomeAssistantService.domainOf("lock.front_door")),
                "domainOf parses prefix");
        require("switch".equals(HomeAssistantService.domainOf("no-dot-here")),
                "missing dot defaults to switch");
        Files.deleteIfExists(tmp);
    }

    private static void require(boolean c, String msg) {
        if (!c) throw new AssertionError(msg);
    }
}
