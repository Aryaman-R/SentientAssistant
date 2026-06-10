package com.sentient.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * Offline, deterministic self-test for {@link InsightService} and the
 * rotation-aware {@link EventLog#readSinceAll}. All stores are hand-authored
 * on temp paths (no ProfileManager, no LLM, no network) and "now" is pinned
 * through the package-visible {@link Clock} constructor seam.
 *
 * <p>Fixture timeline (UTC): now = 2026-06-10T12:00. A 7-day window therefore
 * covers 2026-06-04 .. 2026-06-10; the previous window 2026-05-28 .. 2026-06-03.
 */
public final class InsightSelfTest {

    private static final ZoneId Z = ZoneId.of("UTC");
    private static final long NOW = ms(2026, 6, 10, 12, 0);

    public static void main(String[] args) {
        try {
            testDayBucketingTopCommandsDeltasStreak();
            testDeltasSkippedWhenBothZero();
            testWindowClamping();
            testReadSinceAllRotation();
            testSixtySecondCache();
            testSummaryLine();
            System.out.println("[InsightSelfTest] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[InsightSelfTest] FAILED: " + ae.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("[InsightSelfTest] ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(2);
        }
    }

    // ── Tests ────────────────────────────────────────────

    private static void testDayBucketingTopCommandsDeltasStreak() throws Exception {
        Fixture f = Fixture.populated();
        try {
            JsonObject r = f.svc.compute(7);

            // Day buckets, oldest → newest.
            JsonArray days = r.getAsJsonArray("days");
            require(days.size() == 7, "7 day buckets, got " + days.size());
            require("2026-06-04".equals(day(days, 0).get("date").getAsString()),
                    "oldest bucket is 2026-06-04");
            require("2026-06-10".equals(day(days, 6).get("date").getAsString()),
                    "newest bucket is today");

            JsonObject jun10 = day(days, 6);
            require(jun10.get("chatTurns").getAsInt() == 1, "Jun10 chatTurns=1");
            require(jun10.get("assistantTurns").getAsInt() == 1, "Jun10 assistantTurns=1");
            require(jun10.get("voiceTurns").getAsInt() == 1,
                    "Jun10 voiceTurns=1 (voice_partial rows must NOT count), got "
                            + jun10.get("voiceTurns").getAsInt());
            require(jun10.get("commands").getAsInt() == 1, "Jun10 commands=1");
            require(jun10.get("briefings").getAsInt() == 1, "Jun10 briefings=1");
            require(jun10.get("agentEvents").getAsInt() == 0, "Jun10 agentEvents=0");

            JsonObject jun9 = day(days, 5);
            require(jun9.get("chatTurns").getAsInt() == 1, "Jun9 chatTurns=1");
            require(jun9.get("commands").getAsInt() == 2, "Jun9 commands=2");

            JsonObject jun8 = day(days, 4);
            require(jun8.get("chatTurns").getAsInt() == 1, "Jun8 chatTurns=1");
            require(jun8.get("agentEvents").getAsInt() == 1, "Jun8 agentEvents=1");

            for (int i = 0; i < 4; i++) {
                require(day(days, i).get("chatTurns").getAsInt() == 0,
                        "no chat turns on empty day " + day(days, i).get("date").getAsString());
            }

            // Hour histogram (user nodes only): hours 9, 22, 10.
            JsonArray hours = r.getAsJsonArray("hourHistogram");
            require(hours.size() == 24, "24 hour slots");
            int sum = 0;
            for (var h : hours) sum += h.getAsInt();
            require(sum == 3, "3 user turns in the hour histogram, got " + sum);
            require(hours.get(9).getAsInt() == 1 && hours.get(22).getAsInt() == 1
                            && hours.get(10).getAsInt() == 1, "hours 9/22/10 each have one turn");

            // Models: one tagged assistant node + one missing-model node.
            JsonArray models = r.getAsJsonArray("models");
            require(models.size() == 2, "two model entries, got " + models.size());
            boolean sawGroq = false, sawUnknown = false;
            for (var el : models) {
                JsonObject m = el.getAsJsonObject();
                if ("groq:llama-3.3-70b".equals(m.get("model").getAsString())
                        && m.get("count").getAsInt() == 1) sawGroq = true;
                if ("unknown".equals(m.get("model").getAsString())
                        && m.get("count").getAsInt() == 1) sawUnknown = true;
            }
            require(sawGroq && sawUnknown, "model mix includes groq + unknown");

            // Top commands: SET_TIMER ×2 then ADD_TASK ×1; prev-window OLD excluded.
            JsonArray top = r.getAsJsonArray("topCommands");
            require(top.size() == 2, "two distinct command actions in window, got " + top.size());
            require("SET_TIMER".equals(top.get(0).getAsJsonObject().get("action").getAsString())
                            && top.get(0).getAsJsonObject().get("count").getAsInt() == 2,
                    "SET_TIMER ranked first with count 2");
            require("ADD_TASK".equals(top.get(1).getAsJsonObject().get("action").getAsString()),
                    "ADD_TASK second");

            // Deltas vs previous window (chat 3v1, voice 1v0, commands 3v1).
            JsonArray deltas = r.getAsJsonArray("deltas");
            require(deltas.size() == 3, "three deltas, got " + deltas.size());
            requireDelta(deltas, "chatTurns", 3, 1, 200);
            requireDelta(deltas, "voiceTurns", 1, 0, 100); // previous==0 → pct 100
            requireDelta(deltas, "commands", 3, 1, 200);

            // Streak: user turns on Jun 10/9/8, none on Jun 7.
            require(r.get("streakDays").getAsInt() == 3,
                    "streak is 3 days, got " + r.get("streakDays").getAsInt());

            // KG / memory / cards sections.
            JsonObject kg = r.getAsJsonObject("kg");
            require(kg.get("addedInWindow").getAsInt() == 1, "kg.addedInWindow=1");
            require(kg.get("total").getAsInt() == 2, "kg.total=2");
            require("user likes coffee".equals(
                            kg.getAsJsonArray("topFacts").get(0).getAsString()),
                    "highest-hits triple ranked first");
            JsonObject mem = r.getAsJsonObject("memory");
            require(mem.get("addedInWindow").getAsInt() == 1, "memory.addedInWindow=1");
            require(mem.get("total").getAsInt() == 2, "memory.total=2");
            JsonObject cd = r.getAsJsonObject("cards");
            require(cd.get("total").getAsInt() == 2, "cards.total=2");
            require(cd.get("dueToday").getAsInt() == 1, "cards.dueToday=1");
            require(cd.get("reviewedInWindow").getAsInt() == 1, "cards.reviewedInWindow=1");

            require(r.get("generatedAt").getAsLong() == NOW, "generatedAt is the pinned now");
            require(r.get("windowDays").getAsInt() == 7, "windowDays echoed");
        } finally {
            f.cleanup();
        }
    }

    private static void testDeltasSkippedWhenBothZero() throws Exception {
        Fixture f = Fixture.empty();
        try {
            JsonObject r = f.svc.compute(7);
            require(r.getAsJsonArray("deltas").size() == 0,
                    "all-zero metrics emit no deltas");
            require(r.getAsJsonArray("days").size() == 7, "buckets still present when empty");
            require(r.get("streakDays").getAsInt() == 0, "no turns → streak 0");
        } finally {
            f.cleanup();
        }
    }

    private static void testWindowClamping() throws Exception {
        Fixture f = Fixture.empty();
        try {
            require(f.svc.compute(0).get("windowDays").getAsInt() == 1, "0 clamps to 1");
            require(f.svc.compute(-5).get("windowDays").getAsInt() == 1, "-5 clamps to 1");
            require(f.svc.compute(99).get("windowDays").getAsInt() == 31, "99 clamps to 31");
        } finally {
            f.cleanup();
        }
    }

    private static void testReadSinceAllRotation() throws Exception {
        Path active = tmp();
        String name = active.getFileName().toString();
        Path rotated = active.resolveSibling(name + ".20260603-120000-1");
        Path pruned = active.resolveSibling(name + ".20260520-000000-2");
        try {
            long since = LocalDateTime.of(2026, 6, 4, 0, 0).atZone(Z).toInstant().toEpochMilli();
            // Active file: one row inside the window.
            Files.writeString(active, event("voice_final", ms(2026, 6, 10, 11, 0), null) + "\n"
                    + "not json at all\n", StandardCharsets.UTF_8);
            // Rotated sibling: one row inside the window, one far older.
            Files.writeString(rotated, event("voice_final", ms(2026, 6, 5, 9, 0), null) + "\n"
                    + event("voice_final", ms(2026, 5, 1, 9, 0), null) + "\n", StandardCharsets.UTF_8);
            // A sibling whose mtime predates the window must be cheap-pruned
            // without being read, even if a row inside claims a newer ts.
            Files.writeString(pruned, event("voice_final", ms(2026, 6, 6, 9, 0), null) + "\n",
                    StandardCharsets.UTF_8);
            Files.setLastModifiedTime(pruned, FileTime.fromMillis(ms(2026, 5, 20, 0, 0)));

            EventLog log = new EventLog(active);
            List<JsonObject> rows = log.readSinceAll(since);
            require(rows.size() == 2, "two rows survive (rotated-in-window + active), got " + rows.size());
            require(rows.get(0).get("ts").getAsLong() == ms(2026, 6, 5, 9, 0),
                    "rotated row included and sorted first");
            require(rows.get(1).get("ts").getAsLong() == ms(2026, 6, 10, 11, 0),
                    "active row sorted last (ts ascending)");
            require(rows.stream().noneMatch(o -> o.get("ts").getAsLong() == ms(2026, 5, 1, 9, 0)),
                    "pre-window row in the rotated file filtered out");
            require(rows.stream().noneMatch(o -> o.get("ts").getAsLong() == ms(2026, 6, 6, 9, 0)),
                    "old-mtime sibling cheap-pruned without reading");

            // readSince stays active-file-only (untouched contract).
            require(log.readSince(since).size() == 1, "readSince still reads only the active file");
        } finally {
            cleanup(active);
            cleanup(rotated);
            cleanup(pruned);
        }
    }

    private static void testSixtySecondCache() throws Exception {
        Fixture f = Fixture.empty();
        try {
            JsonObject first = f.svc.compute(7);
            long t0 = first.get("generatedAt").getAsLong();
            f.clock.advanceMillis(30_000);
            JsonObject second = f.svc.compute(7);
            require(second.get("generatedAt").getAsLong() == t0,
                    "second compute within 60s returns the cached snapshot");
            f.clock.advanceMillis(40_000); // 70s total
            JsonObject third = f.svc.compute(7);
            require(third.get("generatedAt").getAsLong() == t0 + 70_000,
                    "compute after TTL recomputes, got generatedAt="
                            + third.get("generatedAt").getAsLong());
        } finally {
            f.cleanup();
        }
    }

    private static void testSummaryLine() throws Exception {
        Fixture f = Fixture.populated();
        try {
            String s = f.svc.summaryLine();
            require(s.contains("3 chats"), "summary carries the weekly chat count: " + s);
            require(s.contains("+200%"), "summary carries the signed chat delta: " + s);
            require(s.contains("1 voice turns") && s.contains("3 commands"),
                    "summary carries voice + command counts: " + s);
            require(s.contains("streak: 3 days"), "summary carries the streak: " + s);
            require(!s.contains("{{"), "summary contains no template tokens");
            int lines = s.split("\n").length;
            require(lines >= 2 && lines <= 4, "summary is 2-4 lines, got " + lines);
        } finally {
            f.cleanup();
        }
    }

    // ── Fixture ──────────────────────────────────────────

    private static final class Fixture {
        final Path events, memories, kgPath, chat, cardsPath;
        final MutableClock clock;
        final InsightService svc;

        private Fixture(Path events, Path memories, Path kgPath, Path chat, Path cardsPath) {
            this.events = events;
            this.memories = memories;
            this.kgPath = kgPath;
            this.chat = chat;
            this.cardsPath = cardsPath;
            this.clock = new MutableClock(Instant.ofEpochMilli(NOW), Z);
            this.svc = new InsightService(
                    new EventLog(events),
                    new MemoryService(memories),
                    new KnowledgeGraphService(kgPath),
                    new ChatGraphStore(chat),
                    new FlashcardService(cardsPath),
                    clock);
        }

        static Fixture empty() throws Exception {
            return new Fixture(tmp(), tmp(), tmp(), tmp(), tmp());
        }

        static Fixture populated() throws Exception {
            Path events = tmp(), memories = tmp(), kgPath = tmp(), chat = tmp(), cardsPath = tmp();

            // Chat graph: 3 user turns Jun 10/9/8 (streak 3, Jun 7 empty), one
            // prev-window user turn (May 30), one ancient, 2 assistant turns.
            List<String> nodes = new ArrayList<>();
            nodes.add(node("u1", "user", ms(2026, 6, 10, 9, 15), null));
            nodes.add(node("a1", "assistant", ms(2026, 6, 10, 9, 16), "groq:llama-3.3-70b"));
            nodes.add(node("u2", "user", ms(2026, 6, 9, 22, 0), null));
            nodes.add(node("a2", "assistant", ms(2026, 6, 9, 22, 1), null)); // model missing → unknown
            nodes.add(node("u3", "user", ms(2026, 6, 8, 10, 0), null));
            nodes.add(node("u4", "user", ms(2026, 5, 30, 10, 0), null));     // previous window
            nodes.add(node("u5", "user", ms(2026, 1, 1, 10, 0), null));      // outside both
            Files.write(chat, nodes, StandardCharsets.UTF_8);

            // Event log: voice_final counts, voice_partial must not; commands
            // with actions; agent_update + briefing; one prev-window command.
            List<String> rows = new ArrayList<>();
            rows.add(event("voice_final", ms(2026, 6, 10, 11, 0), null));
            rows.add(event("voice_partial", ms(2026, 6, 10, 11, 0), null));
            rows.add(event("voice_partial", ms(2026, 6, 10, 11, 0), null));
            rows.add(event("voice_partial", ms(2026, 6, 10, 11, 0), null));
            rows.add(event("command", ms(2026, 6, 10, 11, 1), "SET_TIMER"));
            rows.add(event("command", ms(2026, 6, 9, 18, 0), "SET_TIMER"));
            rows.add(event("command", ms(2026, 6, 9, 18, 5), "ADD_TASK"));
            rows.add(event("agent_update", ms(2026, 6, 8, 13, 0), null));
            rows.add(event("briefing", ms(2026, 6, 10, 7, 30), null));
            rows.add(event("command", ms(2026, 6, 1, 9, 0), "OLD"));         // previous window
            Files.write(events, rows, StandardCharsets.UTF_8);

            // Memory: one entry in window, one before it.
            Files.write(memories, List.of(
                    "{\"id\":\"m1\",\"ts\":" + ms(2026, 6, 9, 12, 0) + ",\"namespace\":\"chat\","
                            + "\"role\":\"user\",\"source\":\"\",\"content\":\"hello\",\"tags\":[]}",
                    "{\"id\":\"m2\",\"ts\":" + ms(2026, 4, 1, 12, 0) + ",\"namespace\":\"chat\","
                            + "\"role\":\"user\",\"source\":\"\",\"content\":\"old\",\"tags\":[]}"),
                    StandardCharsets.UTF_8);

            // KG: one triple created in window (hits 5), one older (hits 2).
            Files.write(kgPath, List.of(
                    "{\"id\":\"k1\",\"subject\":\"user\",\"predicate\":\"likes\",\"object\":\"coffee\","
                            + "\"source\":\"manual\",\"createdAt\":" + ms(2026, 6, 8, 9, 0)
                            + ",\"updatedAt\":" + ms(2026, 6, 8, 9, 0) + ",\"hits\":5}",
                    "{\"id\":\"k2\",\"subject\":\"user\",\"predicate\":\"owns\",\"object\":\"bike\","
                            + "\"source\":\"manual\",\"createdAt\":" + ms(2026, 3, 1, 9, 0)
                            + ",\"updatedAt\":" + ms(2026, 3, 1, 9, 0) + ",\"hits\":2}"),
                    StandardCharsets.UTF_8);

            // Cards: one due today + reviewed in window, one future-due + stale.
            Files.writeString(cardsPath, "{\"cards\":["
                    + "{\"id\":\"c1\",\"deck\":\"d\",\"front\":\"q\",\"back\":\"a\",\"source\":\"\","
                    + "\"ease\":2.5,\"interval\":1,\"repetitions\":1,\"dueDate\":\"2026-06-10\","
                    + "\"lastReviewedMs\":" + ms(2026, 6, 8, 9, 0) + ",\"createdMs\":1},"
                    + "{\"id\":\"c2\",\"deck\":\"d\",\"front\":\"q\",\"back\":\"a\",\"source\":\"\","
                    + "\"ease\":2.5,\"interval\":30,\"repetitions\":3,\"dueDate\":\"2026-07-01\","
                    + "\"lastReviewedMs\":" + ms(2026, 4, 1, 9, 0) + ",\"createdMs\":1}"
                    + "]}", StandardCharsets.UTF_8);

            return new Fixture(events, memories, kgPath, chat, cardsPath);
        }

        void cleanup() {
            InsightSelfTest.cleanup(events);
            InsightSelfTest.cleanup(memories);
            InsightSelfTest.cleanup(kgPath);
            InsightSelfTest.cleanup(chat);
            InsightSelfTest.cleanup(cardsPath);
        }
    }

    // ── Helpers ──────────────────────────────────────────

    /** Settable clock so tests can pin "now" and drive the 60s cache TTL. */
    private static final class MutableClock extends Clock {
        private volatile Instant instant;
        private final ZoneId zone;
        MutableClock(Instant instant, ZoneId zone) { this.instant = instant; this.zone = zone; }
        void advanceMillis(long ms) { instant = instant.plusMillis(ms); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId z) { return new MutableClock(instant, z); }
        @Override public Instant instant() { return instant; }
    }

    private static long ms(int y, int mo, int d, int h, int mi) {
        return LocalDateTime.of(y, mo, d, h, mi).atZone(Z).toInstant().toEpochMilli();
    }

    private static JsonObject day(JsonArray days, int i) {
        return days.get(i).getAsJsonObject();
    }

    private static String node(String id, String role, long ts, String model) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("role", role);
        o.addProperty("content", "content-" + id);
        o.addProperty("ts", ts);
        o.addProperty("session", "s1");
        o.add("parents", new JsonArray());
        if (model != null) o.addProperty("model", model);
        return o.toString();
    }

    private static String event(String type, long ts, String action) {
        JsonObject data = new JsonObject();
        data.addProperty("type", type);
        if (action != null) data.addProperty("action", action);
        JsonObject row = new JsonObject();
        row.addProperty("ts", ts);
        row.addProperty("type", type);
        row.add("data", data);
        return row.toString();
    }

    private static void requireDelta(JsonArray deltas, String metric,
                                     long current, long previous, long pct) {
        for (var el : deltas) {
            JsonObject d = el.getAsJsonObject();
            if (!metric.equals(d.get("metric").getAsString())) continue;
            require(d.get("current").getAsLong() == current,
                    metric + " current=" + current + ", got " + d.get("current").getAsLong());
            require(d.get("previous").getAsLong() == previous,
                    metric + " previous=" + previous + ", got " + d.get("previous").getAsLong());
            require(d.get("pct").getAsLong() == pct,
                    metric + " pct=" + pct + ", got " + d.get("pct").getAsLong());
            return;
        }
        throw new AssertionError("delta for " + metric + " missing");
    }

    private static Path tmp() throws Exception {
        return Files.createTempFile("insight-selftest-", ".ndjson");
    }

    private static void cleanup(Path p) {
        try { Files.deleteIfExists(p); } catch (Exception ignored) {}
        try { Files.deleteIfExists(p.resolveSibling(p.getFileName() + ".tmp")); } catch (Exception ignored) {}
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}
