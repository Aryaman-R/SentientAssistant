package com.sentient.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sentient.util.ProfileManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * STRETCH §7: scheduled briefings + proactive nudges.
 *
 * <p>A briefing is a markdown-templated message ({@code {{username}}},
 * {@code {{tasks_today}}}, {@code {{commitments}}}) that fires at a specific
 * local time on selected days of the week. Each briefing has:
 * <ul>
 *   <li>{@code id} — UUID stable across restarts;</li>
 *   <li>{@code name} — human label ("morning brief", "lights-out");</li>
 *   <li>{@code time} — 24h "HH:mm" local time;</li>
 *   <li>{@code days} — set of {@code MON..SUN} this trigger fires on;</li>
 *   <li>{@code template} — the markdown body with {@code {{slot}}}s;</li>
 *   <li>{@code enabled} — whether the scheduler should fire it;</li>
 *   <li>{@code lastFiredDate} — {@code yyyy-MM-dd} of last fire, used so we
 *       don't double-fire if the service restarts at the wrong second.</li>
 * </ul>
 *
 * <p>Quiet hours: a single (start, end) window per master. When the current
 * time falls in the window, briefings are silenced for that day even if they
 * would otherwise fire.
 *
 * <p>Persistence: {@code ~/.sentient_briefings.json}. Loaded on construct,
 * persisted on every mutation.
 *
 * <p>The actual broadcast is done by a sink {@link Consumer<JsonObject>}
 * supplied at construction; the WebServer wires this to its
 * {@code broadcast()}. Keeping the sink injected makes the service unit-testable
 * without booting Javalin.
 */
public final class BriefingService {

    private static final Path FILE = Paths.get(
            System.getProperty("user.home"), ".sentient_briefings.json");
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ISO_LOCAL_DATE;

    private final Path file;
    private final Consumer<JsonObject> sink;
    private final List<Briefing> briefings = new ArrayList<>();
    private String quietStart = "23:00";
    private String quietEnd = "07:00";

    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> tickTask;
    private volatile boolean running = false;
    /**
     * Optional provider for the {@code {{insights}}} slot (a short plain-text
     * stats summary, see {@code InsightService.summaryLine()}). Injected via
     * setter so this service stays free of statistics (and the existing
     * construction sites stay untouched). Null → the slot renders empty.
     */
    private volatile java.util.function.Supplier<String> insightsSupplier;

    public BriefingService(Consumer<JsonObject> sink) { this(sink, FILE); }
    public BriefingService(Consumer<JsonObject> sink, Path file) {
        this.sink = sink;
        this.file = file;
        load();
    }

    /** Wire the {@code {{insights}}} slot provider (see {@link #render}). */
    public void setInsightsSupplier(java.util.function.Supplier<String> supplier) {
        this.insightsSupplier = supplier;
    }

    public Path file() { return file; }
    public boolean isRunning() { return running; }
    public String quietStart() { return quietStart; }
    public String quietEnd() { return quietEnd; }

    public synchronized void setQuietHours(String start, String end) {
        // Validate format; ignore silently if bad.
        try { LocalTime.parse(start, TIME_FMT); LocalTime.parse(end, TIME_FMT); }
        catch (DateTimeParseException e) { return; }
        this.quietStart = start;
        this.quietEnd = end;
        persist();
    }

    // ── Briefings ──────────────────────────────────────

    public List<Briefing> list() {
        synchronized (briefings) {
            return new ArrayList<>(briefings);
        }
    }

    public Briefing add(String name, String time, Set<DayOfWeek> days, String template) {
        Briefing b = new Briefing();
        b.id = UUID.randomUUID().toString();
        b.name = name;
        b.time = time;
        b.days = days == null ? defaultDays() : new LinkedHashSet<>(days);
        b.template = template;
        b.enabled = true;
        b.lastFiredDate = "";
        synchronized (briefings) {
            briefings.add(b);
            persist();
        }
        return b;
    }

    public boolean remove(String id) {
        synchronized (briefings) {
            boolean removed = briefings.removeIf(b -> b.id.equals(id));
            if (removed) persist();
            return removed;
        }
    }

    public boolean update(String id, String name, String time, Set<DayOfWeek> days,
                          String template, Boolean enabled) {
        synchronized (briefings) {
            for (Briefing b : briefings) {
                if (!b.id.equals(id)) continue;
                if (name != null) b.name = name;
                if (time != null) b.time = time;
                if (days != null) b.days = new LinkedHashSet<>(days);
                if (template != null) b.template = template;
                if (enabled != null) b.enabled = enabled;
                persist();
                return true;
            }
            return false;
        }
    }

    /** Immediately fire a briefing by id (for the "preview" / "test fire" button). */
    public boolean firePreview(String id) {
        Briefing b;
        synchronized (briefings) {
            b = briefings.stream().filter(x -> x.id.equals(id)).findFirst().orElse(null);
        }
        if (b == null) return false;
        fire(b, /*record*/ false);
        return true;
    }

    // ── Lifecycle ──────────────────────────────────────

    public synchronized void start() {
        if (running) return;
        running = true;
        scheduler = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "briefings");
            t.setDaemon(true);
            return t;
        });
        // Tick every 30s; the per-briefing check decides if it should actually fire.
        tickTask = scheduler.scheduleAtFixedRate(this::tick, 5, 30, TimeUnit.SECONDS);
    }

    public synchronized void stop() {
        running = false;
        if (tickTask != null) tickTask.cancel(false);
        if (scheduler != null) scheduler.shutdownNow();
        tickTask = null;
        scheduler = null;
    }

    private void tick() {
        if (isQuiet()) return;
        LocalDateTime now = LocalDateTime.now();
        String today = now.toLocalDate().format(DATE_FMT);
        DayOfWeek dow = now.getDayOfWeek();
        List<Briefing> snapshot;
        synchronized (briefings) { snapshot = new ArrayList<>(briefings); }
        for (Briefing b : snapshot) {
            if (!b.enabled) continue;
            if (b.days != null && !b.days.isEmpty() && !b.days.contains(dow)) continue;
            if (today.equals(b.lastFiredDate)) continue;
            LocalTime fireAt;
            try { fireAt = LocalTime.parse(b.time, TIME_FMT); }
            catch (DateTimeParseException e) { continue; }
            // Fire if now is within +/- 30 seconds of the scheduled time. We
            // also fire if the scheduled time has elapsed today and we never
            // fired (e.g. the master was down at the scheduled minute) — but
            // only if it's at most 30 minutes late.
            LocalTime nowT = now.toLocalTime();
            long minutesPast = java.time.Duration.between(fireAt, nowT).toMinutes();
            if (minutesPast >= 0 && minutesPast <= 30) {
                fire(b, /*record*/ true);
            }
        }
    }

    private void fire(Briefing b, boolean record) {
        try {
            String rendered = render(b.template);
            JsonObject msg = new JsonObject();
            msg.addProperty("type", "briefing");
            msg.addProperty("id", b.id);
            msg.addProperty("name", b.name);
            msg.addProperty("text", rendered);
            msg.addProperty("ts", System.currentTimeMillis());
            sink.accept(msg);
            if (record) {
                synchronized (briefings) {
                    b.lastFiredDate = LocalDate.now().format(DATE_FMT);
                    persist();
                }
            }
        } catch (Exception e) {
            System.err.println("[BriefingService] fire failed: " + e.getMessage());
        }
    }

    private boolean isQuiet() {
        try {
            LocalTime now = LocalTime.now();
            LocalTime qs = LocalTime.parse(quietStart, TIME_FMT);
            LocalTime qe = LocalTime.parse(quietEnd, TIME_FMT);
            if (qs.equals(qe)) return false;
            if (qs.isBefore(qe)) {
                return !now.isBefore(qs) && now.isBefore(qe);
            } else {
                // Window crosses midnight (e.g. 23:00 → 07:00).
                return !now.isBefore(qs) || now.isBefore(qe);
            }
        } catch (Exception e) {
            return false;
        }
    }

    // ── Template rendering ──────────────────────────────

    /** Resolve {@code {{slot}}} placeholders against live profile / time data. */
    public String render(String template) {
        if (template == null) return "";
        String out = template;
        out = out.replace("{{username}}", safeUsername());
        out = out.replace("{{date}}", LocalDate.now().toString());
        out = out.replace("{{time}}", LocalTime.now().withSecond(0).withNano(0).format(TIME_FMT));
        out = out.replace("{{day}}",
                LocalDate.now().getDayOfWeek().toString().substring(0, 1)
                + LocalDate.now().getDayOfWeek().toString().substring(1).toLowerCase());
        out = out.replace("{{commitments}}", joinList(safeCommitments(), "no commitments"));
        out = out.replace("{{habits}}", joinList(safeHabits(), "no habits tracked"));
        out = out.replace("{{tasks_today}}", joinList(tasksToday(), "no tasks for today"));
        out = out.replace("{{goals}}", joinList(safeGoals(), "no goals set"));
        // {{insights}} MUST be replaced last: the supplied text is arbitrary
        // and sequential String.replace would otherwise double-expand any
        // {{slot}} tokens it happens to contain.
        out = out.replace("{{insights}}", safeInsights());
        return out;
    }

    private String safeInsights() {
        try {
            java.util.function.Supplier<String> s = insightsSupplier;
            String text = s == null ? null : s.get();
            return text == null ? "" : text;
        } catch (Exception e) {
            return "";
        }
    }

    private static String joinList(List<String> items, String emptyText) {
        if (items == null || items.isEmpty()) return emptyText;
        if (items.size() <= 3) return String.join(", ", items);
        return String.join(", ", items.subList(0, 3)) + " (+" + (items.size() - 3) + " more)";
    }

    private static String safeUsername() {
        try {
            String u = ProfileManager.getInstance().getUserProfile().username;
            return u == null || u.isEmpty() ? "there" : u;
        } catch (Exception e) { return "there"; }
    }
    private static List<String> safeCommitments() {
        try { return ProfileManager.getInstance().getUserProfile().commitments; }
        catch (Exception e) { return List.of(); }
    }
    private static List<String> safeHabits() {
        try { return ProfileManager.getInstance().getUserProfile().habits; }
        catch (Exception e) { return List.of(); }
    }
    private static List<String> safeGoals() {
        try { return ProfileManager.getInstance().getUserProfile().goals; }
        catch (Exception e) { return List.of(); }
    }
    private static List<String> tasksToday() {
        try {
            String today = LocalDate.now().toString();
            List<String> out = new ArrayList<>();
            for (com.sentient.util.ProfileManager.TaskList tl
                    : ProfileManager.getInstance().getUserProfile().taskLists) {
                for (com.sentient.util.ProfileManager.TaskItem t : tl.items) {
                    if (t.completed) continue;
                    if (t.dueDate != null && t.dueDate.startsWith(today)) {
                        out.add(t.title);
                    }
                }
            }
            return out;
        } catch (Exception e) { return List.of(); }
    }

    // ── Persistence ─────────────────────────────────────

    private synchronized void load() {
        if (!Files.exists(file)) {
            seedDefaults();
            return;
        }
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) { seedDefaults(); return; }
            JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
            if (root.has("quietStart")) quietStart = root.get("quietStart").getAsString();
            if (root.has("quietEnd")) quietEnd = root.get("quietEnd").getAsString();
            if (root.has("briefings") && root.get("briefings").isJsonArray()) {
                JsonArray arr = root.getAsJsonArray("briefings");
                synchronized (briefings) {
                    briefings.clear();
                    for (var el : arr) briefings.add(Briefing.fromJson(el.getAsJsonObject()));
                }
            }
            if (briefings.isEmpty()) seedDefaults();
        } catch (Exception e) {
            System.err.println("[BriefingService] load failed: " + e.getMessage());
            seedDefaults();
        }
    }

    private void seedDefaults() {
        // One sensible weekday morning brief enabled by default.
        Briefing morning = new Briefing();
        morning.id = UUID.randomUUID().toString();
        morning.name = "Morning brief";
        morning.time = "07:30";
        morning.days = defaultDays();
        morning.template = "Good morning, {{username}}. It's {{day}} {{date}} {{time}}. "
                + "Today's tasks: {{tasks_today}}. Commitments: {{commitments}}.";
        morning.enabled = false;     // disabled by default so we don't surprise the user
        morning.lastFiredDate = "";
        synchronized (briefings) {
            briefings.add(morning);
            persist();
        }
    }

    private static Set<DayOfWeek> defaultDays() {
        return new LinkedHashSet<>(Arrays.asList(
                DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
                DayOfWeek.THURSDAY, DayOfWeek.FRIDAY));
    }

    private synchronized void persist() {
        try {
            JsonObject root = new JsonObject();
            root.addProperty("quietStart", quietStart);
            root.addProperty("quietEnd", quietEnd);
            JsonArray arr = new JsonArray();
            for (Briefing b : briefings) arr.add(b.toJson());
            root.add("briefings", arr);
            com.sentient.util.AtomicWrite.writeString(file, root.toString());
        } catch (IOException e) {
            System.err.println("[BriefingService] persist failed: " + e.getMessage());
        }
    }

    // ── Briefing record ─────────────────────────────────

    public static final class Briefing {
        public String id;
        public String name;
        public String time;          // "HH:mm"
        public Set<DayOfWeek> days = new LinkedHashSet<>();
        public String template;
        public boolean enabled;
        public String lastFiredDate;

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("name", name);
            o.addProperty("time", time);
            o.addProperty("template", template);
            o.addProperty("enabled", enabled);
            if (lastFiredDate != null) o.addProperty("lastFiredDate", lastFiredDate);
            JsonArray d = new JsonArray();
            for (DayOfWeek dw : days) d.add(dw.name());
            o.add("days", d);
            return o;
        }

        public static Briefing fromJson(JsonObject o) {
            Briefing b = new Briefing();
            b.id = o.has("id") ? o.get("id").getAsString() : UUID.randomUUID().toString();
            b.name = o.has("name") ? o.get("name").getAsString() : "Briefing";
            b.time = o.has("time") ? o.get("time").getAsString() : "07:30";
            b.template = o.has("template") ? o.get("template").getAsString() : "";
            b.enabled = o.has("enabled") && o.get("enabled").getAsBoolean();
            b.lastFiredDate = o.has("lastFiredDate") ? o.get("lastFiredDate").getAsString() : "";
            if (o.has("days") && o.get("days").isJsonArray()) {
                for (var el : o.getAsJsonArray("days")) {
                    try { b.days.add(DayOfWeek.valueOf(el.getAsString().toUpperCase(Locale.ROOT))); }
                    catch (Exception ignored) {}
                }
            }
            return b;
        }
    }
}
