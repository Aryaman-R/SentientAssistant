package com.sentient.service;

import com.google.gson.JsonObject;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Offline, deterministic self-test for {@link AlarmService}. No threads, no
 * files: {@code tick()} is driven directly with a settable clock, a fake
 * alarms supplier and a list-backed sink.
 */
public final class AlarmSelfTest {

    private static final ZoneId Z = ZoneId.of("UTC");

    public static void main(String[] args) {
        try {
            testNormalizeTime();
            testFiresInsideWindowWithBothMessageShapes();
            testNoFireOutsideWindow();
            testNoDoubleFireSameDay();
            testRefiresNextDay();
            testMalformedEntriesIgnored();
            System.out.println("[AlarmSelfTest] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[AlarmSelfTest] FAILED: " + ae.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("[AlarmSelfTest] ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(2);
        }
    }

    private static void testNormalizeTime() {
        require("07:30".equals(AlarmService.normalizeTime("7:30")), "7:30 zero-pads to 07:30");
        require("07:30".equals(AlarmService.normalizeTime("07:30")), "07:30 stays 07:30");
        require("07:30".equals(AlarmService.normalizeTime("  7:30  ")), "whitespace trimmed");
        require("23:59".equals(AlarmService.normalizeTime("23:59")), "23:59 valid");
        require("00:00".equals(AlarmService.normalizeTime("0:00")), "midnight valid");
        require(AlarmService.normalizeTime("24:00") == null, "24:00 invalid");
        require(AlarmService.normalizeTime("7:60") == null, "minute 60 invalid");
        require(AlarmService.normalizeTime("7:3") == null, "single-digit minutes invalid");
        require(AlarmService.normalizeTime("730") == null, "missing colon invalid");
        require(AlarmService.normalizeTime("ab:cd") == null, "non-numeric invalid");
        require(AlarmService.normalizeTime("") == null, "empty invalid");
        require(AlarmService.normalizeTime(null) == null, "null invalid");
    }

    private static void testFiresInsideWindowWithBothMessageShapes() {
        List<JsonObject> sink = new ArrayList<>();
        MutableClock clock = new MutableClock(at(2026, 6, 10, 7, 30, 10), Z);
        // Single-digit entry on purpose: the fired param must be normalized.
        AlarmService svc = new AlarmService(() -> List.of("7:30"), sink::add, clock);

        svc.tick();
        require(sink.size() == 2, "exactly two messages on fire, got " + sink.size());
        JsonObject cmd = sink.get(0);
        require("command".equals(cmd.get("type").getAsString()), "first message is type=command");
        require("ALARM_FIRED".equals(cmd.get("action").getAsString()), "action=ALARM_FIRED");
        require("07:30".equals(cmd.get("param").getAsString()),
                "param normalized to 07:30, got " + cmd.get("param").getAsString());
        JsonObject sys = sink.get(1);
        require("system".equals(sys.get("type").getAsString()), "second message is type=system");
        require("⏰ Alarm: 07:30".equals(sys.get("text").getAsString()),
                "system text shape, got " + sys.get("text").getAsString());
    }

    private static void testNoFireOutsideWindow() {
        // 10 seconds early — no fire.
        List<JsonObject> sink = new ArrayList<>();
        MutableClock clock = new MutableClock(at(2026, 6, 10, 7, 29, 50), Z);
        AlarmService svc = new AlarmService(() -> List.of("07:30"), sink::add, clock);
        svc.tick();
        require(sink.isEmpty(), "no fire before the alarm time");

        // Exactly +90s — the window is [t, t+90s), so no fire.
        List<JsonObject> sink2 = new ArrayList<>();
        MutableClock clock2 = new MutableClock(at(2026, 6, 10, 7, 31, 30), Z);
        AlarmService svc2 = new AlarmService(() -> List.of("07:30"), sink2::add, clock2);
        svc2.tick();
        require(sink2.isEmpty(), "no fire at exactly +90s (window is half-open)");

        // +89s — still inside.
        List<JsonObject> sink3 = new ArrayList<>();
        MutableClock clock3 = new MutableClock(at(2026, 6, 10, 7, 31, 29), Z);
        AlarmService svc3 = new AlarmService(() -> List.of("07:30"), sink3::add, clock3);
        svc3.tick();
        require(sink3.size() == 2, "fires at +89s (inside the window)");
    }

    private static void testNoDoubleFireSameDay() {
        List<JsonObject> sink = new ArrayList<>();
        MutableClock clock = new MutableClock(at(2026, 6, 10, 7, 30, 5), Z);
        AlarmService svc = new AlarmService(() -> List.of("07:30"), sink::add, clock);

        svc.tick();
        require(sink.size() == 2, "first tick fires");
        svc.tick();
        require(sink.size() == 2, "immediate second tick does not re-fire");
        clock.advanceSeconds(40); // still inside the 90s window
        svc.tick();
        require(sink.size() == 2, "later tick the same day does not re-fire");
    }

    private static void testRefiresNextDay() {
        List<JsonObject> sink = new ArrayList<>();
        MutableClock clock = new MutableClock(at(2026, 6, 10, 7, 30, 5), Z);
        AlarmService svc = new AlarmService(() -> List.of("07:30"), sink::add, clock);

        svc.tick();
        require(sink.size() == 2, "fires on day one");
        clock.advanceSeconds(24 * 3600); // 2026-06-11T07:30:05
        svc.tick();
        require(sink.size() == 4, "re-fires the next day, got " + sink.size() + " messages");
        require("ALARM_FIRED".equals(sink.get(2).get("action").getAsString()),
                "next-day fire is a fresh ALARM_FIRED");
    }

    private static void testMalformedEntriesIgnored() {
        List<JsonObject> sink = new ArrayList<>();
        MutableClock clock = new MutableClock(at(2026, 6, 10, 7, 30, 5), Z);
        List<String> alarms = Arrays.asList("banana", "25:00", "7:3", "", null, "  ");
        AlarmService svc = new AlarmService(() -> alarms, sink::add, clock);
        svc.tick(); // must neither throw nor fire
        require(sink.isEmpty(), "malformed entries are silently tolerated");

        // A valid alarm mixed in with garbage still fires.
        List<JsonObject> sink2 = new ArrayList<>();
        List<String> mixed = Arrays.asList("banana", "07:30", null);
        AlarmService svc2 = new AlarmService(() -> mixed, sink2::add, clock);
        svc2.tick();
        require(sink2.size() == 2, "valid alarm among garbage still fires");

        // A throwing supplier is tolerated too.
        AlarmService svc3 = new AlarmService(
                () -> { throw new RuntimeException("boom"); }, sink2::add, clock);
        svc3.tick();
        require(sink2.size() == 2, "throwing supplier is swallowed");
    }

    // ── Helpers ──────────────────────────────────────────

    private static Instant at(int y, int mo, int d, int h, int mi, int s) {
        return LocalDateTime.of(y, mo, d, h, mi, s).atZone(Z).toInstant();
    }

    /** Settable clock so tests can position "now" exactly. */
    private static final class MutableClock extends Clock {
        private volatile Instant instant;
        private final ZoneId zone;
        MutableClock(Instant instant, ZoneId zone) { this.instant = instant; this.zone = zone; }
        void advanceSeconds(long s) { instant = instant.plusSeconds(s); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId z) { return new MutableClock(instant, z); }
        @Override public Instant instant() { return instant; }
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}
