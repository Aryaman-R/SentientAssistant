package com.sentient.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/**
 * One long-running agent (STRETCH §5). A goal in natural language, decomposed
 * into an ordered plan of steps, each executed by an LLM, with cost accounting
 * and a final deliverable artefact.
 *
 * <p>This is a plain data object: Gson serialises the whole thing to
 * {@code ~/.sentient_agents/<id>.json} on every state change (see
 * {@link AgentStore}). Keep all fields Gson-friendly — no cyclic references, no
 * transient logic state. The live execution state (cancel flags, worker
 * threads) lives in {@link AgentRuntime}, never here.
 */
public class AgentRecord {

    /** Lifecycle of the agent as a whole. */
    public enum Status { PENDING, PLANNING, RUNNING, PAUSED, DONE, FAILED, CANCELLED }

    /** Lifecycle of a single plan step. */
    public enum StepStatus { PENDING, RUNNING, DONE, FAILED, SKIPPED }

    public String id;
    public String goal;
    public Status status = Status.PENDING;
    /** Which LLM engine actually ran this agent (groq / openclaw / local). */
    public String engine = "";

    public long createdAt;
    public long updatedAt;
    public long startedAt;   // when execution began (0 until it does)
    public long endedAt;     // terminal timestamp (0 until terminal)

    /** Final deliverable, set on clean completion. */
    public String summary = "";
    /** Human-readable reason when status is FAILED / CANCELLED / PAUSED. */
    public String error = "";

    // ── Budget caps ──────────────────────────────────────
    public int maxTokens = 100_000;
    public int maxSteps = 12;
    public long maxWallclockMs = 6L * 60 * 60 * 1000; // 6 hours
    /**
     * Self-critique rounds run after the summary (0 = skip). Each round a critic
     * judges the deliverable and, if it asks for changes, a reviser improves it.
     * Bounded by {@link AgentRuntime#MAX_REVIEW_ROUNDS} and the token/wallclock
     * budget. Default 1 — one cheap polish pass that meaningfully lifts quality.
     */
    public int maxReviewRounds = 1;

    // ── Spent (estimates) ────────────────────────────────
    public int tokensUsed = 0;
    public int stepsRun = 0;
    /** Self-critique rounds actually performed. */
    public int reviewRounds = 0;
    /** Rough dollar estimate; see {@link AgentRuntime#COST_PER_1K}. */
    public double costEst = 0.0;

    public List<Step> steps = new ArrayList<>();
    public List<Artefact> artefacts = new ArrayList<>();
    public List<Event> events = new ArrayList<>();

    /** A single decomposed sub-task. */
    public static class Step {
        public String id;
        public String title;
        public String detail = "";
        public StepStatus status = StepStatus.PENDING;
        public String prompt = "";   // full executor prompt — kept for the audit view
        public String result = "";   // executor output
        public int tokensIn = 0;
        public int tokensOut = 0;
        public long startedAt;
        public long endedAt;
    }

    /** A produced output the user can download / open in chat. */
    public static class Artefact {
        public String name;
        public String mime = "text/markdown";
        public String body = "";
        public long createdAt;
    }

    /** An entry in the agent's audit log. */
    public static class Event {
        public long ts;
        public String kind;     // info | plan | step | review | budget | error | done | cancel
        public String message;

        public Event() {}
        public Event(long ts, String kind, String message) {
            this.ts = ts; this.kind = kind; this.message = message;
        }
    }

    // ── Convenience ──────────────────────────────────────

    public boolean isTerminal() {
        return status == Status.DONE || status == Status.FAILED || status == Status.CANCELLED;
    }

    public int doneSteps() {
        int n = 0;
        for (Step s : steps) if (s.status == StepStatus.DONE) n++;
        return n;
    }

    public void touch() { this.updatedAt = System.currentTimeMillis(); }

    public void log(String kind, String message) {
        events.add(new Event(System.currentTimeMillis(), kind, message));
        touch();
    }

    /** Find a step by id (used by the audit view), or null. */
    public Step step(String stepId) {
        for (Step s : steps) if (s.id.equals(stepId)) return s;
        return null;
    }

    /**
     * Compact JSON for the agent-list view and WebSocket push — everything the
     * card UI needs without shipping the (potentially large) step bodies.
     */
    public JsonObject summaryJson() {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("goal", goal);
        o.addProperty("status", status.name());
        o.addProperty("engine", engine);
        o.addProperty("createdAt", createdAt);
        o.addProperty("updatedAt", updatedAt);
        o.addProperty("doneSteps", doneSteps());
        o.addProperty("totalSteps", steps.size());
        o.addProperty("tokensUsed", tokensUsed);
        o.addProperty("maxTokens", maxTokens);
        o.addProperty("costEst", costEst);
        o.addProperty("artefacts", artefacts.size());
        o.addProperty("error", error);
        return o;
    }

    /** Full JSON for the detail / audit view. */
    public JsonObject fullJson() {
        JsonObject o = summaryJson();
        o.addProperty("summary", summary);
        o.addProperty("startedAt", startedAt);
        o.addProperty("endedAt", endedAt);
        o.addProperty("stepsRun", stepsRun);
        o.addProperty("maxSteps", maxSteps);
        o.addProperty("maxWallclockMs", maxWallclockMs);
        o.addProperty("maxReviewRounds", maxReviewRounds);
        o.addProperty("reviewRounds", reviewRounds);

        JsonArray stepArr = new JsonArray();
        for (Step s : steps) {
            JsonObject so = new JsonObject();
            so.addProperty("id", s.id);
            so.addProperty("title", s.title);
            so.addProperty("detail", s.detail);
            so.addProperty("status", s.status.name());
            so.addProperty("prompt", s.prompt);
            so.addProperty("result", s.result);
            so.addProperty("tokensIn", s.tokensIn);
            so.addProperty("tokensOut", s.tokensOut);
            so.addProperty("startedAt", s.startedAt);
            so.addProperty("endedAt", s.endedAt);
            stepArr.add(so);
        }
        o.add("steps", stepArr);

        JsonArray artArr = new JsonArray();
        for (Artefact a : artefacts) {
            JsonObject ao = new JsonObject();
            ao.addProperty("name", a.name);
            ao.addProperty("mime", a.mime);
            ao.addProperty("createdAt", a.createdAt);
            ao.addProperty("bytes", a.body == null ? 0 : a.body.length());
            artArr.add(ao);
        }
        o.add("artefacts", artArr);

        JsonArray evArr = new JsonArray();
        for (Event e : events) {
            JsonObject eo = new JsonObject();
            eo.addProperty("ts", e.ts);
            eo.addProperty("kind", e.kind);
            eo.addProperty("message", e.message);
            evArr.add(eo);
        }
        o.add("events", evArr);
        return o;
    }

    public Artefact artefact(String name) {
        for (Artefact a : artefacts) if (a.name.equals(name)) return a;
        return null;
    }
}
