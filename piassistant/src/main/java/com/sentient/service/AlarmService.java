package com.sentient.service;

import com.google.gson.JsonObject;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Fires the profile-stored {@code "HH:mm"} alarms. SET_ALARM/DELETE_ALARM have
 * been advertised in {@link Prompts} forever, and the profile has had an
 * {@code alarms} list with add/remove setters — but nothing ever rang. This
 * service closes that loop.
 *
 * <p>Dependencies are functional seams so the self-test can drive it without
 * threads, files or a ProfileManager singleton:
 * <ul>
 *   <li>{@code alarmsSupplier} — the current alarm strings (WebServer wires a
 *       snapshot of {@code ProfileManager…getUserProfile().alarms});</li>
 *   <li>{@code broadcastSink} — where fire messages go (WebServer wires
 *       {@code broadcast});</li>
 *   <li>{@code clock} — the time source (tests pin it).</li>
 * </ul>
 *
 * <p>Fire condition: an alarm {@code "HH:mm"} fires when local now is within
 * {@code [alarmTime, alarmTime + 90s)} AND it hasn't already fired for that
 * alarm string today. The 90-second window comfortably covers the 20-second
 * scheduler tick. Last-fired tracking is in-memory only, so alarms re-arm on
 * restart (a master restarted inside the window will ring again — acceptable
 * for an alarm). Malformed entries are tolerated silently.
 *
 * <p>On fire, TWO messages go through the sink:
 * <pre>{type:"command", action:"ALARM_FIRED", param:"HH:mm"}
 * {type:"system", text:"⏰ Alarm: HH:mm"}</pre>
 *
 * <p>Scheduler model copied from {@link BriefingService}: daemon thread,
 * {@link #stop()} wired into {@code WebServer.stop()} so shutdown can't hang.
 */
public final class AlarmService {

    /** Accepts "7:30" or "07:30" (normalizeTime zero-pads before this is used). */
    private static final DateTimeFormatter PARSE_FMT = DateTimeFormatter.ofPattern("H:mm");
    private static final long FIRE_WINDOW_SECONDS = 90;

    private final Supplier<List<String>> alarmsSupplier;
    private final Consumer<JsonObject> sink;
    private final Clock clock;
    /** alarm string (as stored) → local date it last fired. In-memory only. */
    private final Map<String, LocalDate> lastFired = new ConcurrentHashMap<>();

    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> tickTask;
    private volatile boolean running = false;

    public AlarmService(Supplier<List<String>> alarmsSupplier,
                        Consumer<JsonObject> broadcastSink, Clock clock) {
        this.alarmsSupplier = alarmsSupplier;
        this.sink = broadcastSink;
        this.clock = clock;
    }

    /**
     * Validate + normalize a {@code H:mm}/{@code HH:mm} time string to
     * zero-padded {@code HH:mm}. Returns {@code null} when invalid. Shared by
     * the [CMD:SET_ALARM] handler, the REST endpoints and the tick loop.
     */
    public static String normalizeTime(String raw) {
        if (raw == null) return null;
        String t = raw.trim();
        if (!t.matches("\\d{1,2}:\\d{2}")) return null;
        int colon = t.indexOf(':');
        // Explicit range check — DateTimeFormatter's SMART resolver would
        // quietly turn "24:00" into midnight instead of rejecting it.
        int h = Integer.parseInt(t.substring(0, colon));
        int m = Integer.parseInt(t.substring(colon + 1));
        if (h > 23 || m > 59) return null;
        return String.format("%02d:%02d", h, m);
    }

    // ── Lifecycle ──────────────────────────────────────

    public synchronized void start() {
        if (running) return;
        running = true;
        scheduler = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "alarms");
            t.setDaemon(true);
            return t;
        });
        // Tick every 20s; the fire window is 90s so a tick can't miss an alarm.
        tickTask = scheduler.scheduleAtFixedRate(this::tick, 5, 20, TimeUnit.SECONDS);
    }

    public synchronized void stop() {
        running = false;
        if (tickTask != null) tickTask.cancel(false);
        if (scheduler != null) scheduler.shutdownNow();
        tickTask = null;
        scheduler = null;
    }

    public boolean isRunning() { return running; }

    // ── Tick ───────────────────────────────────────────

    /** Package-visible so the self-test can drive it without threads. */
    void tick() {
        List<String> alarms;
        try {
            alarms = alarmsSupplier.get();
        } catch (Exception e) {
            return;
        }
        if (alarms == null) return;
        LocalDateTime now = LocalDateTime.now(clock);
        LocalDate today = now.toLocalDate();
        for (String raw : new ArrayList<>(alarms)) {
            if (raw == null) continue;
            String normalized = normalizeTime(raw);
            if (normalized == null) continue; // malformed entry — tolerate silently
            if (today.equals(lastFired.get(raw))) continue; // already rang today
            LocalDateTime fireAt = LocalDateTime.of(today, LocalTime.parse(normalized, PARSE_FMT));
            long pastSeconds = Duration.between(fireAt, now).getSeconds();
            if (pastSeconds >= 0 && pastSeconds < FIRE_WINDOW_SECONDS) {
                lastFired.put(raw, today);
                fire(normalized);
            }
        }
    }

    private void fire(String hhmm) {
        try {
            JsonObject cmd = new JsonObject();
            cmd.addProperty("type", "command");
            cmd.addProperty("action", "ALARM_FIRED");
            cmd.addProperty("param", hhmm);
            sink.accept(cmd);
            JsonObject sys = new JsonObject();
            sys.addProperty("type", "system");
            sys.addProperty("text", "⏰ Alarm: " + hhmm);
            sink.accept(sys);
        } catch (Exception e) {
            System.err.println("[AlarmService] fire failed: " + e.getMessage());
        }
    }
}
