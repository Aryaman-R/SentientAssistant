package com.sentient.service;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * STRETCH §7 read side: pure-statistics insights computed over the existing
 * per-master stores. No LLM calls, no ProfileManager — everything is derived
 * from constructor-injected services so it's testable offline:
 * <ul>
 *   <li>{@link ChatGraphStore} — chat volume per day (typed user turns never
 *       reach the event log, so chat counts MUST come from here), assistant
 *       model mix, hour-of-day histogram, streaks;</li>
 *   <li>{@link EventLog} — voice turns ({@code voice_final} only;
 *       {@code voice_partial} fires per partial decode and is noise),
 *       {@code command} actions, {@code agent_update} and {@code briefing}
 *       fires. Reads go through the rotation-aware
 *       {@link EventLog#readSinceAll} so a window crossing the 25 MB rotation
 *       boundary doesn't show bogus drops;</li>
 *   <li>{@link KnowledgeGraphService} — facts learned in the window + the
 *       most re-asserted triples;</li>
 *   <li>{@link MemoryService} — memories added in the window (the 5000-entry
 *       in-RAM mirror cap is fine for windows ≤ 31 days);</li>
 *   <li>{@link FlashcardService} — totals, due-today, reviews in the window.</li>
 * </ul>
 *
 * <p>Results are cached for 60 seconds per window length so the REST endpoint
 * can't hammer the file-backed reads ({@code readSinceAll} re-reads NDJSON on
 * every call).
 *
 * <p>Per-master by design: the event log and chat graph never replicate over
 * the mesh, so neither do insights.
 */
public final class InsightService {

    private static final long CACHE_TTL_MS = 60_000;

    private final EventLog eventLog;
    private final MemoryService memory;
    private final KnowledgeGraphService kg;
    private final ChatGraphStore chatGraph;
    private final FlashcardService cards;
    private final Clock clock;

    private static final class Cached {
        final long at;
        final JsonObject result;
        Cached(long at, JsonObject result) { this.at = at; this.result = result; }
    }
    /** windowDays → cached result. */
    private final Map<Integer, Cached> cache = new ConcurrentHashMap<>();

    public InsightService(EventLog eventLog, MemoryService memory,
                          KnowledgeGraphService kg, ChatGraphStore chatGraph,
                          FlashcardService cards) {
        this(eventLog, memory, kg, chatGraph, cards, Clock.systemDefaultZone());
    }

    /** Test seam — pin "now" (and the local zone) with a fixed/mutable clock. */
    InsightService(EventLog eventLog, MemoryService memory,
                   KnowledgeGraphService kg, ChatGraphStore chatGraph,
                   FlashcardService cards, Clock clock) {
        this.eventLog = eventLog;
        this.memory = memory;
        this.kg = kg;
        this.chatGraph = chatGraph;
        this.cards = cards;
        this.clock = clock;
    }

    /**
     * Compute (or return the ≤60s-old cached) insight snapshot over the last
     * {@code windowDays} calendar days ending today. Clamped to 1..31.
     */
    public JsonObject compute(int windowDays) {
        int days = Math.max(1, Math.min(31, windowDays));
        Cached c = cache.get(days);
        if (c != null && clock.millis() - c.at < CACHE_TTL_MS) return c.result;
        synchronized (this) {
            c = cache.get(days);
            long now = clock.millis();
            if (c != null && now - c.at < CACHE_TTL_MS) return c.result;
            JsonObject result = computeFresh(days, now);
            cache.put(days, new Cached(now, result));
            return result;
        }
    }

    /**
     * 2–4 line plain-text mini summary of the last 7 days, for the briefing
     * {@code {{insights}}} slot. Stats only — BriefingService stays LLM- and
     * statistics-free.
     */
    public String summaryLine() {
        try {
            JsonObject o = compute(7);
            long chats = 0, voice = 0, cmds = 0;
            for (var el : o.getAsJsonArray("days")) {
                JsonObject d = el.getAsJsonObject();
                chats += d.get("chatTurns").getAsLong();
                voice += d.get("voiceTurns").getAsLong();
                cmds += d.get("commands").getAsLong();
            }
            String chatPct = "";
            for (var el : o.getAsJsonArray("deltas")) {
                JsonObject d = el.getAsJsonObject();
                if ("chatTurns".equals(d.get("metric").getAsString())) {
                    long pct = d.get("pct").getAsLong();
                    chatPct = " (" + (pct >= 0 ? "+" : "") + pct + "% vs last week)";
                    break;
                }
            }
            JsonObject kgO = o.getAsJsonObject("kg");
            JsonObject memO = o.getAsJsonObject("memory");
            JsonObject cardO = o.getAsJsonObject("cards");
            StringBuilder sb = new StringBuilder();
            sb.append("This week: ").append(chats).append(" chats").append(chatPct)
              .append(", ").append(voice).append(" voice turns, ")
              .append(cmds).append(" commands.\n");
            sb.append("Learned ").append(kgO.get("addedInWindow").getAsLong())
              .append(" new facts, ").append(memO.get("addedInWindow").getAsLong())
              .append(" new memories; ").append(cardO.get("reviewedInWindow").getAsLong())
              .append(" cards reviewed (").append(cardO.get("dueToday").getAsLong())
              .append(" due today).\n");
            sb.append("Chat streak: ").append(o.get("streakDays").getAsLong()).append(" days.");
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    // ── Computation ─────────────────────────────────────

    private JsonObject computeFresh(int days, long nowMs) {
        ZoneId zone = clock.getZone();
        LocalDate today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate();
        LocalDate windowStartDate = today.minusDays(days - 1L);
        long windowStartMs = windowStartDate.atStartOfDay(zone).toInstant().toEpochMilli();
        long prevStartMs = windowStartDate.minusDays(days).atStartOfDay(zone).toInstant().toEpochMilli();

        // Per-day buckets, oldest → newest. [chat, assistant, voice, command, agent, briefing]
        Map<String, int[]> buckets = new LinkedHashMap<>();
        for (int i = 0; i < days; i++) {
            buckets.put(windowStartDate.plusDays(i).toString(), new int[6]);
        }

        // ── Chat graph: chat volume, models, hour histogram, streak, deltas ──
        long chatCur = 0, chatPrev = 0;
        int[] hourHist = new int[24];
        Map<String, Integer> modelCounts = new LinkedHashMap<>();
        Set<LocalDate> userTurnDates = new HashSet<>();
        for (JsonObject node : chatGraph.all()) {
            long ts = longOr(node, "ts");
            if (ts <= 0) continue;
            String role = strOr(node, "role");
            var zdt = Instant.ofEpochMilli(ts).atZone(zone);
            String dayKey = zdt.toLocalDate().toString();
            boolean inWindow = ts >= windowStartMs;
            if ("user".equals(role)) {
                userTurnDates.add(zdt.toLocalDate());
                if (inWindow) {
                    chatCur++;
                    bump(buckets, dayKey, 0);
                    hourHist[zdt.getHour()]++;
                } else if (ts >= prevStartMs) {
                    chatPrev++;
                }
            } else if ("assistant".equals(role) && inWindow) {
                bump(buckets, dayKey, 1);
                String model = strOr(node, "model");
                modelCounts.merge(model == null || model.isEmpty() ? "unknown" : model, 1, Integer::sum);
            }
        }

        // ── Event log: voice / commands / agents / briefings + deltas ──
        long voiceCur = 0, voicePrev = 0, cmdCur = 0, cmdPrev = 0;
        Map<String, Integer> cmdActions = new LinkedHashMap<>();
        for (JsonObject e : eventLog.readSinceAll(prevStartMs)) {
            long ts = longOr(e, "ts");
            if (ts <= 0) continue;
            String type = strOr(e, "type");
            if (type == null) continue;
            boolean inWindow = ts >= windowStartMs;
            String dayKey = Instant.ofEpochMilli(ts).atZone(zone).toLocalDate().toString();
            switch (type) {
                case "voice_final": // NOT voice_partial — that fires per partial decode
                    if (inWindow) { voiceCur++; bump(buckets, dayKey, 2); }
                    else voicePrev++;
                    break;
                case "command":
                    if (inWindow) {
                        cmdCur++;
                        bump(buckets, dayKey, 3);
                        if (e.has("data") && e.get("data").isJsonObject()) {
                            JsonObject data = e.getAsJsonObject("data");
                            String action = strOr(data, "action");
                            if (action != null && !action.isEmpty()) {
                                cmdActions.merge(action, 1, Integer::sum);
                            }
                        }
                    } else {
                        cmdPrev++;
                    }
                    break;
                case "agent_update":
                    if (inWindow) bump(buckets, dayKey, 4);
                    break;
                case "briefing":
                    if (inWindow) bump(buckets, dayKey, 5);
                    break;
                default:
                    break;
            }
        }

        // ── Assemble ──
        JsonObject out = new JsonObject();
        out.addProperty("generatedAt", nowMs);
        out.addProperty("windowDays", days);

        JsonArray dayArr = new JsonArray();
        for (Map.Entry<String, int[]> e : buckets.entrySet()) {
            int[] b = e.getValue();
            JsonObject d = new JsonObject();
            d.addProperty("date", e.getKey());
            d.addProperty("chatTurns", b[0]);
            d.addProperty("assistantTurns", b[1]);
            d.addProperty("voiceTurns", b[2]);
            d.addProperty("commands", b[3]);
            d.addProperty("agentEvents", b[4]);
            d.addProperty("briefings", b[5]);
            dayArr.add(d);
        }
        out.add("days", dayArr);

        JsonArray topCommands = new JsonArray();
        cmdActions.entrySet().stream()
                .sorted((a, b) -> {
                    int byCount = Integer.compare(b.getValue(), a.getValue());
                    return byCount != 0 ? byCount : a.getKey().compareTo(b.getKey());
                })
                .limit(8)
                .forEach(en -> {
                    JsonObject o = new JsonObject();
                    o.addProperty("action", en.getKey());
                    o.addProperty("count", en.getValue());
                    topCommands.add(o);
                });
        out.add("topCommands", topCommands);

        JsonArray models = new JsonArray();
        modelCounts.entrySet().stream()
                .sorted((a, b) -> {
                    int byCount = Integer.compare(b.getValue(), a.getValue());
                    return byCount != 0 ? byCount : a.getKey().compareTo(b.getKey());
                })
                .forEach(en -> {
                    JsonObject o = new JsonObject();
                    o.addProperty("model", en.getKey());
                    o.addProperty("count", en.getValue());
                    models.add(o);
                });
        out.add("models", models);

        JsonArray hours = new JsonArray();
        for (int h : hourHist) hours.add(h);
        out.add("hourHistogram", hours);

        // Knowledge graph.
        JsonObject kgO = new JsonObject();
        List<KnowledgeGraphService.Triple> triples = kg.all();
        long kgAdded = triples.stream().filter(t -> t.createdAt >= windowStartMs).count();
        kgO.addProperty("addedInWindow", kgAdded);
        kgO.addProperty("total", kg.size());
        JsonArray topFacts = new JsonArray();
        triples.stream()
                .sorted((a, b) -> Integer.compare(b.hits, a.hits))
                .limit(5)
                .forEach(t -> topFacts.add(t.subject + " " + t.predicate + " " + t.object));
        kgO.add("topFacts", topFacts);
        out.add("kg", kgO);

        // Memory (mirror-capped at 5000 entries — fine for ≤31-day windows).
        JsonObject memO = new JsonObject();
        long memAdded = memory.all().stream().filter(en -> en.ts >= windowStartMs).count();
        memO.addProperty("addedInWindow", memAdded);
        memO.addProperty("total", memory.size());
        out.add("memory", memO);

        // Flashcards.
        JsonObject cardO = new JsonObject();
        List<FlashcardService.Card> allCards = cards.all();
        cardO.addProperty("total", allCards.size());
        cardO.addProperty("dueToday", cards.dueBy(today).size());
        cardO.addProperty("reviewedInWindow",
                allCards.stream().filter(cd -> cd.lastReviewedMs >= windowStartMs).count());
        out.add("cards", cardO);

        // Streak: consecutive calendar days ending today with ≥1 user turn.
        int streak = 0;
        LocalDate d = today;
        while (userTurnDates.contains(d)) {
            streak++;
            d = d.minusDays(1);
        }
        out.addProperty("streakDays", streak);

        // Deltas vs the previous equal-length window.
        JsonArray deltas = new JsonArray();
        addDelta(deltas, "chatTurns", chatCur, chatPrev);
        addDelta(deltas, "voiceTurns", voiceCur, voicePrev);
        addDelta(deltas, "commands", cmdCur, cmdPrev);
        out.add("deltas", deltas);

        return out;
    }

    private static void addDelta(JsonArray arr, String metric, long current, long previous) {
        if (current == 0 && previous == 0) return; // nothing to say
        long pct = previous == 0
                ? 100
                : Math.round((current - previous) * 100.0 / previous);
        JsonObject d = new JsonObject();
        d.addProperty("metric", metric);
        d.addProperty("current", current);
        d.addProperty("previous", previous);
        d.addProperty("pct", pct);
        arr.add(d);
    }

    private static void bump(Map<String, int[]> buckets, String dayKey, int idx) {
        int[] b = buckets.get(dayKey);
        if (b != null) b[idx]++;
    }

    private static long longOr(JsonObject o, String key) {
        if (o == null || !o.has(key) || o.get(key).isJsonNull()) return 0L;
        try { return o.get(key).getAsLong(); } catch (Exception e) { return 0L; }
    }

    private static String strOr(JsonObject o, String key) {
        if (o == null || !o.has(key) || o.get(key).isJsonNull()) return null;
        try { return o.get(key).getAsString(); } catch (Exception e) { return null; }
    }
}
