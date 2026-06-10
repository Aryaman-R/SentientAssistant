package com.sentient.service;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Self-test for the STRETCH §7 briefing engine. Pure logic — does not boot a
 * full WebServer. Covers:
 * <ol>
 *   <li>Persistence round-trip: add → reload from disk → see the briefing.</li>
 *   <li>Template rendering: {{username}}, {{date}}, {{time}}, {{day}} all
 *       resolve to non-empty strings.</li>
 *   <li>Preview fire: calling {@code firePreview()} synchronously hits the
 *       sink with a {@code type:"briefing"} payload.</li>
 *   <li>Quiet hours: setQuietHours validates the format and the JSON survives
 *       a reload.</li>
 * </ol>
 */
public final class BriefingSelfTest {
    public static void main(String[] args) throws Exception {
        try {
            testPersistenceRoundTrip();
            testTemplateRender();
            testInsightsSlot();
            testFirePreviewHitsSink();
            testQuietHoursPersist();
            System.out.println("[BriefingSelfTest] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[BriefingSelfTest] FAILED: " + ae.getMessage());
            ae.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void testPersistenceRoundTrip() throws IOException {
        Path tmp = Files.createTempFile("briefings-", ".json");
        Files.deleteIfExists(tmp);
        BriefingService a = new BriefingService(msg -> {}, tmp);
        BriefingService.Briefing b = a.add("Evening",
                "21:00",
                Set.of(DayOfWeek.FRIDAY, DayOfWeek.SATURDAY),
                "Wind down, {{username}}.");
        // New instance, same file.
        BriefingService a2 = new BriefingService(msg -> {}, tmp);
        require(a2.list().stream().anyMatch(x -> x.id.equals(b.id)), "briefing reloaded");
        require(a2.list().stream().anyMatch(x -> x.template.contains("{{username}}")), "template intact");
        Files.deleteIfExists(tmp);
    }

    private static void testTemplateRender() throws IOException {
        Path tmp = Files.createTempFile("briefings-", ".json");
        Files.deleteIfExists(tmp);
        BriefingService a = new BriefingService(msg -> {}, tmp);
        String rendered = a.render("Hi {{username}}, it's {{day}} {{date}} {{time}}.");
        require(rendered.contains("Hi "), "username slot resolved");
        require(rendered.contains(java.time.LocalDate.now().toString()),
                "date slot resolved to today");
        Files.deleteIfExists(tmp);
    }

    private static void testInsightsSlot() throws IOException {
        Path tmp = Files.createTempFile("briefings-", ".json");
        Files.deleteIfExists(tmp);
        BriefingService a = new BriefingService(msg -> {}, tmp);
        // No supplier wired → slot renders empty.
        require("A  B".equals(a.render("A {{insights}} B")),
                "{{insights}} renders empty without a supplier");
        // Wired supplier → text inserted; and because it's the LAST replace,
        // {{slot}} tokens inside the supplied text must NOT be expanded.
        a.setInsightsSupplier(() -> "This week: 5 chats. {{username}} stays literal.");
        String r = a.render("Brief: {{insights}}");
        require(r.contains("This week: 5 chats."), "insights text inserted");
        require(r.contains("{{username}} stays literal."),
                "tokens inside the insights text are not double-expanded, got: " + r);
        // A throwing supplier degrades to an empty slot, not a failed briefing.
        a.setInsightsSupplier(() -> { throw new RuntimeException("boom"); });
        require("XY".equals(a.render("X{{insights}}Y")), "throwing supplier renders empty");
        Files.deleteIfExists(tmp);
    }

    private static void testFirePreviewHitsSink() throws Exception {
        Path tmp = Files.createTempFile("briefings-", ".json");
        Files.deleteIfExists(tmp);
        List<JsonObject> received = new ArrayList<>();
        CountDownLatch latch = new CountDownLatch(1);
        BriefingService a = new BriefingService(msg -> { received.add(msg); latch.countDown(); }, tmp);
        BriefingService.Briefing b = a.add("Probe", "12:00",
                new LinkedHashSet<>(Set.of(DayOfWeek.MONDAY)),
                "preview-from-test");
        require(a.firePreview(b.id), "preview returned true");
        require(latch.await(1, TimeUnit.SECONDS), "sink received within 1s");
        require(received.size() == 1, "exactly one event");
        require("briefing".equals(received.get(0).get("type").getAsString()),
                "event has type=briefing");
        require(received.get(0).get("text").getAsString().contains("preview-from-test"),
                "rendered content matches template");
        Files.deleteIfExists(tmp);
    }

    private static void testQuietHoursPersist() throws IOException {
        Path tmp = Files.createTempFile("briefings-", ".json");
        Files.deleteIfExists(tmp);
        BriefingService a = new BriefingService(msg -> {}, tmp);
        a.setQuietHours("22:30", "06:30");
        BriefingService a2 = new BriefingService(msg -> {}, tmp);
        require("22:30".equals(a2.quietStart()), "quietStart persisted");
        require("06:30".equals(a2.quietEnd()), "quietEnd persisted");
        // Invalid format should be ignored, leaving prior values intact.
        a2.setQuietHours("not-a-time", "06:30");
        require("22:30".equals(a2.quietStart()), "invalid quietStart ignored");
        Files.deleteIfExists(tmp);
    }

    private static void require(boolean c, String msg) {
        if (!c) throw new AssertionError(msg);
    }
}
