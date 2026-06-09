package com.sentient.agent;

import com.sentient.agent.AgentRecord.Status;
import com.sentient.agent.AgentRecord.Step;
import com.sentient.agent.AgentRecord.StepStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The long-running agent runtime (STRETCH §5).
 *
 * <p>You give an agent a goal in natural language. A background worker thread
 * then: (1) asks the LLM to decompose the goal into an ordered plan, (2)
 * executes each step with the LLM, threading prior results forward, and (3)
 * synthesises a final deliverable. Progress is persisted to {@link AgentStore}
 * after every state change and pushed to the UI through {@code listener}, so
 * you can close the laptop and the work keeps going on master.
 *
 * <p><b>Safety by design.</b> The executor is a pure reasoning/drafting loop —
 * it has no tool access and emits no {@code [CMD:…]} side effects. An
 * unsupervised loop that could control devices, spend money, or delete tasks is
 * a foot-gun, so v1 produces text artefacts only. Tool use is intentionally
 * future work, gated behind explicit per-tool consent.
 *
 * <p><b>Budgets.</b> Each agent has a token cap, a step cap, and a wallclock
 * cap (defaults 100k / 12 / 6h). Caps are checked between steps; exceeding one
 * aborts the agent but keeps the partial {@code report.md}.
 *
 * <p><b>Durability.</b> Agents survive restarts: anything left
 * {@code RUNNING}/{@code PLANNING} when the JVM stops is flipped to
 * {@code PAUSED} (on shutdown and again on the next boot via
 * {@link #recoverInterrupted()}), and {@link #resume(String)} continues from
 * the first unfinished step — planning is skipped because the steps already
 * exist.
 *
 * <p>The whole runtime is verifiable offline: {@link AgentSelfTest} injects a
 * deterministic {@link AgentLlm} stub and exercises the full lifecycle, budget
 * aborts, cancellation, persistence, and crash recovery without a live model.
 */
public class AgentRuntime {

    /** Rough blended $/1k-token estimate for the cost meter. Display only. */
    public static final double COST_PER_1K = 0.0007;

    /** How many agents may run at once. Keeps a Pi from melting. */
    private static final int MAX_CONCURRENT = 3;

    /** Absolute ceiling on plan size regardless of the requested cap. */
    private static final int HARD_STEP_CAP = 25;

    /** Absolute ceiling on self-critique rounds regardless of the requested cap. */
    public static final int MAX_REVIEW_ROUNDS = 3;

    private static final Pattern STEP_LINE =
            Pattern.compile("^\\s*(?:\\d+\\s*[.)\\-:]|[-*•])\\s*(.+)$");

    private final AgentStore store;
    private final AgentLlm llm;
    private final Supplier<String> currentEngine;
    private final Consumer<AgentRecord> listener;
    private final ExecutorService executor;

    private final ConcurrentHashMap<String, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();
    /** Ids deleted while a worker is still live — their late saves are dropped. */
    private final java.util.Set<String> deleted = ConcurrentHashMap.newKeySet();
    private volatile boolean shuttingDown = false;
    private final AtomicLong idSeq = new AtomicLong(0);

    public AgentRuntime(AgentStore store, AgentLlm llm,
                        Supplier<String> currentEngine, Consumer<AgentRecord> listener) {
        this.store = store;
        this.llm = llm;
        this.currentEngine = currentEngine != null ? currentEngine : () -> "";
        this.listener = listener;
        this.executor = Executors.newFixedThreadPool(MAX_CONCURRENT, runnable -> {
            Thread t = new Thread(runnable, "agent-worker");
            t.setDaemon(true);
            return t;
        });
    }

    /** Convenience for the self-test: no engine label, a plain listener. */
    public AgentRuntime(AgentStore store, AgentLlm llm, Consumer<AgentRecord> listener) {
        this(store, llm, () -> "test", listener);
    }

    // ── Public API ───────────────────────────────────────

    public AgentRecord create(String goal) { return create(goal, 0, 0, 0); }

    public AgentRecord create(String goal, int maxTokens, int maxSteps, long maxWallclockMs) {
        return create(goal, maxTokens, maxSteps, maxWallclockMs, -1);
    }

    /**
     * Create + dispatch an agent. Zero for any cap means "use the default";
     * a negative {@code maxReviewRounds} likewise keeps the default (1).
     */
    public AgentRecord create(String goal, int maxTokens, int maxSteps, long maxWallclockMs, int maxReviewRounds) {
        AgentRecord r = new AgentRecord();
        r.id = "agt_" + Long.toHexString(System.currentTimeMillis())
                + "_" + Long.toHexString(idSeq.incrementAndGet());
        r.goal = goal == null ? "" : goal.trim();
        r.createdAt = System.currentTimeMillis();
        r.updatedAt = r.createdAt;
        if (maxTokens > 0) r.maxTokens = maxTokens;
        if (maxSteps > 0) r.maxSteps = Math.min(maxSteps, HARD_STEP_CAP);
        if (maxWallclockMs > 0) r.maxWallclockMs = maxWallclockMs;
        if (maxReviewRounds >= 0) r.maxReviewRounds = Math.min(maxReviewRounds, MAX_REVIEW_ROUNDS);
        r.log("info", "Agent created.");
        persistAndNotify(r);
        dispatch(r);
        return r;
    }

    public List<AgentRecord> list() { return store.list(); }

    public AgentRecord get(String id) { return store.load(id); }

    public boolean delete(String id) {
        AtomicBoolean f = cancelFlags.get(id);
        if (f != null) {
            // A worker is live — tombstone the id so its in-flight save doesn't
            // resurrect the file, and ask it to stop. The tombstone is cleared
            // when the worker exits (see dispatch's finally).
            deleted.add(id);
            f.set(true);
        }
        return store.delete(id);
    }

    /** Request cancellation. Running agents stop after the current step. */
    public boolean cancel(String id) {
        AtomicBoolean f = cancelFlags.get(id);
        if (f != null) {
            f.set(true);
            return true;
        }
        // No live worker — flip directly if it's still cancellable.
        AgentRecord r = store.load(id);
        if (r == null || r.isTerminal()) return false;
        cancelOut(r);
        return true;
    }

    /** Resume a paused agent from its first unfinished step. */
    public boolean resume(String id) {
        AgentRecord r = store.load(id);
        if (r == null || r.status != Status.PAUSED) return false;
        // Fast reject if a worker is already live; dispatch's putIfAbsent is the
        // authoritative atomic gate against a concurrent double-resume.
        if (cancelFlags.containsKey(id)) return false;
        r.error = "";
        // Restart the wallclock window so a long pause doesn't instantly trip the
        // time cap. The token + step caps are unchanged, so total work stays bounded.
        r.startedAt = System.currentTimeMillis();
        for (Step s : r.steps) if (s.status == StepStatus.RUNNING) s.status = StepStatus.PENDING;
        r.log("info", "Resuming.");
        persistAndNotify(r);
        return dispatch(r);
    }

    /**
     * Boot-time recovery: anything left mid-flight by a crash/kill is parked as
     * PAUSED so the user can resume it. No notify — there are no clients yet.
     */
    public int recoverInterrupted() {
        int n = 0;
        for (AgentRecord r : store.list()) {
            if (r.status == Status.RUNNING || r.status == Status.PLANNING) {
                r.status = Status.PAUSED;
                r.error = "Interrupted by a restart — resume to continue.";
                for (Step s : r.steps) if (s.status == StepStatus.RUNNING) s.status = StepStatus.PENDING;
                r.log("info", "Parked as paused after restart.");
                store.save(r);
                n++;
            }
        }
        if (n > 0) System.out.println("[AgentRuntime] Parked " + n + " interrupted agent(s) as paused.");
        return n;
    }

    /** Stop accepting work and park running agents for the next boot. */
    public void shutdown() {
        shuttingDown = true;
        for (AtomicBoolean f : cancelFlags.values()) f.set(true);
        executor.shutdownNow();
        // Let interrupted workers drain before we park RUNNING/PLANNING records, so a
        // worker's last-gasp persist can't overwrite the PAUSED snapshot we write next.
        try { executor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        for (AgentRecord r : store.list()) {
            if (r.status == Status.RUNNING || r.status == Status.PLANNING) {
                r.status = Status.PAUSED;
                r.error = "Paused on shutdown — resume to continue.";
                for (Step s : r.steps) if (s.status == StepStatus.RUNNING) s.status = StepStatus.PENDING;
                store.save(r);
            }
        }
    }

    // ── Worker ───────────────────────────────────────────

    /**
     * Admit + dispatch a worker for {@code r}. Returns false (without dispatching)
     * if a worker is already live for this id — {@code cancelFlags.putIfAbsent} is
     * the atomic admission gate, so two concurrent resumes/dispatches for the same
     * id can't spawn two workers (which would double token spend and corrupt the
     * record via last-writer-wins persistence).
     */
    private boolean dispatch(AgentRecord r) {
        AtomicBoolean flag = new AtomicBoolean(false);
        if (cancelFlags.putIfAbsent(r.id, flag) != null) {
            return false; // a worker is already live for this id
        }
        try {
            executor.submit(() -> {
                try {
                    runAgent(r);
                } catch (Throwable t) {
                    r.status = Status.FAILED;
                    r.endedAt = System.currentTimeMillis();
                    r.error = t.getMessage() != null ? t.getMessage() : t.toString();
                    r.log("error", "Failed: " + r.error);
                    buildReportArtefact(r);
                    persistAndNotify(r);
                } finally {
                    cancelFlags.remove(r.id);
                    deleted.remove(r.id);
                }
            });
            return true;
        } catch (RejectedExecutionException rej) {
            cancelFlags.remove(r.id); // release the admission token we just took
            r.status = Status.PAUSED;
            r.error = "Runtime is shutting down — resume after restart.";
            persistAndNotify(r);
            return false;
        }
    }

    private void runAgent(AgentRecord r) {
        AtomicBoolean cancel = cancelFlags.computeIfAbsent(r.id, k -> new AtomicBoolean(false));
        if (r.startedAt == 0) r.startedAt = System.currentTimeMillis();
        if (r.engine == null || r.engine.isBlank()) r.engine = safeEngineLabel();

        // ── PLAN (skipped on resume — steps already exist) ──
        if (r.steps.isEmpty()) {
            r.status = Status.PLANNING;
            r.log("info", "Planning the work…");
            persistAndNotify(r);
            if (cancel.get()) { cancelOut(r); return; }

            Completion plan = llmCall(r, plannerSystem(r), plannerUser(r));
            for (Step s : parsePlan(plan.text, r.maxSteps, r.goal)) r.steps.add(s);
            r.log("plan", "Decomposed into " + r.steps.size() + " step(s).");
            persistAndNotify(r);
        }

        // ── EXECUTE ──
        r.status = Status.RUNNING;
        persistAndNotify(r);
        for (int i = 0; i < r.steps.size(); i++) {
            Step s = r.steps.get(i);
            if (s.status == StepStatus.DONE) continue;
            if (cancel.get()) { cancelOut(r); return; }
            if (shuttingDown) { pauseOut(r, "Interrupted by shutdown — resume to continue."); return; }

            String over = budgetExceeded(r);
            if (over != null) { abortOut(r, "Budget reached (" + over + ")."); return; }

            s.status = StepStatus.RUNNING;
            s.startedAt = System.currentTimeMillis();
            persistAndNotify(r);

            s.prompt = executorUser(r, i);
            Completion c = llmCall(r, executorSystem(r), s.prompt);
            s.result = c.text;
            s.tokensIn = c.tokensIn;
            s.tokensOut = c.tokensOut;
            s.status = StepStatus.DONE;
            s.endedAt = System.currentTimeMillis();
            r.stepsRun++;
            r.log("step", "Finished step " + (i + 1) + ": " + s.title);
            persistAndNotify(r);
        }

        if (cancel.get()) { cancelOut(r); return; }

        // ── FINALIZE: summarise, then optionally self-review ──
        // Budget is checked between steps, but the summary is an extra LLM call —
        // guard it too so a run that lands right at maxTokens can't overshoot with
        // a full summary completion.
        String overBudget = budgetExceeded(r);
        if (overBudget != null) { abortOut(r, "Budget reached (" + overBudget + ")."); return; }

        buildReportArtefact(r);
        try {
            Completion sum = llmCall(r, summarySystem(r), summaryUser(r));
            r.summary = sum.text;
            addArtefact(r, "summary.md", "text/markdown", r.summary);
            persistAndNotify(r);

            // Self-critique → revise. Bounded by maxReviewRounds, the budget, and
            // cancellation; updates r.summary + summary.md in place when it improves
            // the deliverable, and never throws — a review hiccup leaves the
            // already-accepted summary untouched.
            reviewAndRevise(r, cancel);
        } catch (Exception e) {
            // The real work is already saved in report.md; don't fail the agent
            // just because the final polish call couldn't be made.
            if (r.summary == null || r.summary.isBlank()) {
                r.summary = "Work complete — see report.md. (No polished summary: " + describe(e) + ")";
            }
            r.log("info", "Summary step skipped: " + describe(e));
        }

        // A cancel or shutdown that landed during the (optional) review phase must
        // win over a DONE result — mirror the in-loop guards used during execution.
        if (cancel.get()) { cancelOut(r); return; }
        if (shuttingDown) { pauseOut(r, "Interrupted by shutdown — resume to continue."); return; }

        r.status = Status.DONE;
        r.endedAt = System.currentTimeMillis();
        r.log("done", "Done — " + r.doneSteps() + "/" + r.steps.size()
                + " steps, ~" + r.tokensUsed + " tokens, ~$" + fmt(r.costEst) + ".");
        persistAndNotify(r);
    }

    // ── Self-review (critic → reviser) ───────────────────

    /**
     * Optional self-critique loop. Each round a critic call judges the current
     * deliverable against the goal (verdict ACCEPT / REVISE plus concrete notes);
     * on REVISE a reviser call produces an improved version. The loop stops when
     * the critic accepts, the round cap is reached, the budget is hit, the agent
     * is cancelled, or an LLM call fails.
     *
     * <p>Defensive by contract: this never throws and never returns null. A
     * failure mid-review simply ends the loop with the best deliverable so far,
     * so the already-accepted summary is never lost to a flaky polish call. Each
     * round's critique and the pre-revision draft are kept as artefacts for the
     * audit trail.
     */
    private void reviewAndRevise(AgentRecord r, AtomicBoolean cancel) {
        int rounds = Math.min(Math.max(r.maxReviewRounds, 0), MAX_REVIEW_ROUNDS);
        String deliverable = r.summary; // start from the accepted summary
        for (int round = 1; round <= rounds; round++) {
            if (cancel.get() || shuttingDown) break;
            String over = budgetExceeded(r);
            if (over != null) { r.log("budget", "Self-review stopped: budget reached (" + over + ")."); break; }

            Critique crit;
            try {
                String raw = llmCall(r, criticSystem(r), criticUser(r, deliverable)).text;
                addArtefact(r, "critique-" + round + ".md", "text/markdown", raw);
                crit = parseCritique(raw);
            } catch (Exception e) {
                r.log("info", "Self-review round " + round + " skipped: " + describe(e));
                break;
            }
            r.reviewRounds = round;
            if (crit.accept) {
                r.log("review", "Self-review round " + round + ": accepted.");
                persistAndNotify(r);
                break;
            }
            r.log("review", "Self-review round " + round + ": revising — " + truncate(crit.notes, 160));
            persistAndNotify(r);

            if (cancel.get() || shuttingDown) break;
            over = budgetExceeded(r);
            if (over != null) { r.log("budget", "Self-review stopped before revising: budget reached (" + over + ")."); break; }

            try {
                addArtefact(r, "draft-" + round + ".md", "text/markdown", deliverable); // keep the pre-revision draft
                String revised = llmCall(r, reviserSystem(r), reviserUser(r, deliverable, crit.notes)).text;
                if (revised != null && !revised.isBlank()) {
                    deliverable = revised;
                    r.summary = deliverable; // keep the field in sync with summary.md
                    addArtefact(r, "summary.md", "text/markdown", deliverable);
                    persistAndNotify(r);
                }
            } catch (Exception e) {
                r.log("info", "Self-review revision " + round + " skipped: " + describe(e));
                break;
            }
        }
    }

    /** Critic verdict: whether to accept the draft, plus the improvement notes. */
    static final class Critique {
        final boolean accept;
        final String notes;
        Critique(boolean accept, String notes) { this.accept = accept; this.notes = notes; }
    }

    /**
     * The verdict line the critic is asked to emit. Anchored to the start of a
     * line (optionally behind a markdown bullet / blockquote marker) so prose
     * like "the verdict: revise this later" can't false-trigger a rewrite, and
     * tolerant of spacing around the colon. Detection and note-stripping use this
     * one pattern so they can never disagree.
     */
    private static final Pattern VERDICT_LINE =
            Pattern.compile("(?im)^[ \\t>*\\-]*VERDICT\\s*:\\s*(ACCEPT|REVISE)\\b");

    /**
     * Parse a critic completion. We revise only on an explicit {@code VERDICT:
     * REVISE} line; anything else — an ACCEPT, a missing verdict, or no text at
     * all — is treated as ACCEPT so a confused critic can't burn the budget on
     * pointless rewrites. The first verdict line wins (the prompt asks for it
     * first).
     */
    static Critique parseCritique(String raw) {
        if (raw == null) return new Critique(true, "");
        Matcher m = VERDICT_LINE.matcher(raw);
        boolean revise = m.find() && "REVISE".equalsIgnoreCase(m.group(1));
        String notes = VERDICT_LINE.matcher(raw).replaceAll("").strip();
        return new Critique(!revise, notes);
    }

    // ── Terminal transitions ─────────────────────────────

    private void cancelOut(AgentRecord r) {
        r.status = Status.CANCELLED;
        r.endedAt = System.currentTimeMillis();
        if (r.error == null || r.error.isBlank()) r.error = "Cancelled by user.";
        buildReportArtefact(r);
        r.log("cancel", "Cancelled.");
        persistAndNotify(r);
    }

    private void abortOut(AgentRecord r, String reason) {
        r.status = Status.FAILED;
        r.endedAt = System.currentTimeMillis();
        r.error = reason;
        buildReportArtefact(r);
        r.log("budget", reason);
        persistAndNotify(r);
    }

    private void pauseOut(AgentRecord r, String reason) {
        r.status = Status.PAUSED;
        r.error = reason;
        r.log("info", reason);
        persistAndNotify(r);
    }

    // ── LLM + accounting ─────────────────────────────────

    private Completion llmCall(AgentRecord r, String sys, String user) {
        int tin = estTokens(sys) + estTokens(user);
        String text;
        try {
            text = llm.complete(sys, user);
        } catch (Exception e) {
            throw new RuntimeException(describe(e), e);
        }
        if (text == null) text = "";
        int tout = estTokens(text);
        r.tokensUsed += tin + tout;
        r.costEst += (tin + tout) / 1000.0 * COST_PER_1K;
        return new Completion(text, tin, tout);
    }

    /** Returns a reason string if a cap is hit, else null. */
    private String budgetExceeded(AgentRecord r) {
        if (r.tokensUsed >= r.maxTokens) return "~" + r.tokensUsed + " tokens ≥ " + r.maxTokens;
        if (r.stepsRun >= r.maxSteps) return r.stepsRun + " steps ≥ " + r.maxSteps;
        long elapsed = System.currentTimeMillis() - r.startedAt;
        if (elapsed >= r.maxWallclockMs) return (elapsed / 1000) + "s wallclock ≥ " + (r.maxWallclockMs / 1000) + "s";
        return null;
    }

    private static int estTokens(String s) {
        if (s == null || s.isEmpty()) return 0;
        return Math.max(1, (s.length() + 3) / 4); // ~4 chars/token heuristic
    }

    private String safeEngineLabel() {
        try {
            String l = currentEngine.get();
            return l == null ? "" : l;
        } catch (Exception e) {
            return "";
        }
    }

    private static String describe(Throwable e) {
        String m = e.getMessage();
        return (m == null || m.isBlank()) ? e.getClass().getSimpleName() : m;
    }

    private static String fmt(double d) { return String.format("%.4f", d); }

    private static final class Completion {
        final String text; final int tokensIn; final int tokensOut;
        Completion(String text, int tokensIn, int tokensOut) {
            this.text = text; this.tokensIn = tokensIn; this.tokensOut = tokensOut;
        }
    }

    // ── Artefacts ────────────────────────────────────────

    private void addArtefact(AgentRecord r, String name, String mime, String body) {
        r.artefacts.removeIf(a -> a.name.equals(name));
        AgentRecord.Artefact a = new AgentRecord.Artefact();
        a.name = name;
        a.mime = mime;
        a.body = body == null ? "" : body;
        a.createdAt = System.currentTimeMillis();
        r.artefacts.add(a);
    }

    /** Always-available, no-LLM consolidation of the work done so far. */
    private void buildReportArtefact(AgentRecord r) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Agent report\n\n");
        sb.append("**Goal:** ").append(r.goal).append("\n\n");
        if (!r.steps.isEmpty()) {
            sb.append("## Plan\n\n");
            for (int i = 0; i < r.steps.size(); i++) {
                Step s = r.steps.get(i);
                sb.append(i + 1).append(". ").append(s.title);
                if (s.detail != null && !s.detail.isBlank()) sb.append(" — ").append(s.detail);
                sb.append("  *(").append(s.status.name().toLowerCase()).append(")*\n");
            }
            sb.append("\n## Step results\n\n");
            for (int i = 0; i < r.steps.size(); i++) {
                Step s = r.steps.get(i);
                if (s.result == null || s.result.isBlank()) continue;
                sb.append("### Step ").append(i + 1).append(": ").append(s.title).append("\n\n");
                sb.append(s.result.strip()).append("\n\n");
            }
        }
        addArtefact(r, "report.md", "text/markdown", sb.toString());
    }

    // ── Plan parsing ─────────────────────────────────────

    static List<Step> parsePlan(String text, int maxSteps, String goal) {
        List<Step> out = new ArrayList<>();
        if (text != null) {
            for (String raw : text.split("\\R")) {
                Matcher m = STEP_LINE.matcher(raw);
                if (!m.matches()) continue;
                String body = m.group(1).strip();
                if (body.isEmpty()) continue;
                Step s = new Step();
                s.id = "s" + (out.size() + 1);
                String[] td = splitTitleDetail(body);
                s.title = td[0];
                s.detail = td[1];
                out.add(s);
                if (out.size() >= maxSteps) break;
            }
        }
        if (out.isEmpty()) {
            Step s = new Step();
            s.id = "s1";
            s.title = "Complete the goal";
            s.detail = goal == null ? "" : goal;
            out.add(s);
        }
        return out;
    }

    private static String[] splitTitleDetail(String body) {
        for (String sep : new String[]{" — ", " – ", ": ", " - "}) {
            int idx = body.indexOf(sep);
            if (idx > 0) {
                return new String[]{ body.substring(0, idx).strip(), body.substring(idx + sep.length()).strip() };
            }
        }
        return new String[]{ body, "" };
    }

    // ── Prompts ──────────────────────────────────────────

    private String plannerSystem(AgentRecord r) {
        return """
                You are the planning module of an autonomous assistant that does background work for its owner.
                Given a GOAL, break it into a short, ordered list of concrete sub-tasks that, executed in sequence, accomplish it.

                Rules:
                - Between 3 and %d steps. Fewer is better if the goal is simple.
                - Each step must be independently actionable by a capable language model that has NO internet access and NO tools — it can reason, draft, analyse, compare, and summarise from its own knowledge and the outputs of earlier steps, nothing else.
                - Do not include steps that require fetching live data, calling APIs, or taking real-world actions.
                - Order steps so each builds on the previous one; end with a step that assembles the final deliverable.

                Output ONLY the numbered list, one step per line, in exactly this form:
                N. Short title — what to produce in this step

                No preamble, no commentary, no closing remarks.
                """.formatted(Math.min(r.maxSteps, HARD_STEP_CAP));
    }

    private String plannerUser(AgentRecord r) {
        return "GOAL:\n" + r.goal;
    }

    private String executorSystem(AgentRecord r) {
        return """
                You are the execution module of an autonomous assistant working toward a larger GOAL for its owner.
                You receive the overall goal, the full plan, the results of previous steps, and the CURRENT step.

                Produce the actual work product for the current step — write the draft, do the analysis, make the comparison — as if handing finished work to the owner. Be concrete, specific, and self-contained. Do not describe what you would do; do it.

                You have no internet and no tools. Reason from your own knowledge and the prior results. If the step genuinely needs external data you don't have, state briefly what's missing, then give the best possible answer from general knowledge anyway.

                Output only the work product for the current step. No meta-commentary.
                """;
    }

    private String executorUser(AgentRecord r, int stepIndex) {
        StringBuilder sb = new StringBuilder();
        sb.append("GOAL:\n").append(r.goal).append("\n\n");
        sb.append("FULL PLAN:\n").append(planListing(r)).append("\n");
        String prior = priorResults(r, stepIndex);
        if (!prior.isBlank()) {
            sb.append("\nRESULTS SO FAR:\n").append(prior).append("\n");
        }
        Step cur = r.steps.get(stepIndex);
        sb.append("\nCURRENT STEP ").append(stepIndex + 1).append(": ").append(cur.title);
        if (cur.detail != null && !cur.detail.isBlank()) sb.append(" — ").append(cur.detail);
        sb.append("\n\nProduce the work product for the current step.");
        return sb.toString();
    }

    private String summarySystem(AgentRecord r) {
        return """
                You are wrapping up an autonomous work session for the owner.
                Given the GOAL and every step result, write the final deliverable: a short executive summary first (2–4 sentences), then the consolidated, polished output.

                Use Markdown. Do not mention that you are an AI, and do not narrate the process — just present the finished work as if a capable assistant had completed it.
                """;
    }

    private String summaryUser(AgentRecord r) {
        StringBuilder sb = new StringBuilder();
        sb.append("GOAL:\n").append(r.goal).append("\n\nSTEP RESULTS:\n");
        for (int i = 0; i < r.steps.size(); i++) {
            Step s = r.steps.get(i);
            if (s.result == null || s.result.isBlank()) continue;
            sb.append("\n[Step ").append(i + 1).append(" — ").append(s.title).append("]\n");
            sb.append(truncate(s.result, 2000)).append("\n");
        }
        return sb.toString();
    }

    private String criticSystem(AgentRecord r) {
        return """
                You are the quality reviewer for an autonomous assistant. You are given the owner's GOAL and a DRAFT deliverable produced for it. Judge — strictly but fairly — whether the draft fully and accurately accomplishes the goal.

                Begin your reply with exactly one of these lines:
                VERDICT: ACCEPT
                VERDICT: REVISE

                Choose ACCEPT when the draft is correct, complete, well-organised, and needs no material change. Choose REVISE when it has factual errors, gaps, missed parts of the goal, unclear sections, or weak structure.

                If you chose REVISE, follow the verdict line with a short bullet list of the most important, concrete improvements — only changes that materially improve the deliverable. Be specific and actionable. Do not rewrite the draft yourself. Hold a high bar, but do not invent problems: a genuinely strong draft must be accepted.
                """;
    }

    private String criticUser(AgentRecord r, String deliverable) {
        return "GOAL:\n" + r.goal + "\n\nDRAFT DELIVERABLE:\n" + truncate(deliverable, 4000);
    }

    private String reviserSystem(AgentRecord r) {
        return """
                You are revising a deliverable for the owner based on reviewer feedback. You are given the GOAL, the current DRAFT, and the reviewer's REQUESTED IMPROVEMENTS. Produce an improved final version that addresses every point of feedback while keeping everything that was already good.

                Output only the revised deliverable in Markdown — no meta-commentary, no "here is the revised version", and no mention of the review process.
                """;
    }

    private String reviserUser(AgentRecord r, String deliverable, String notes) {
        return "GOAL:\n" + r.goal
                + "\n\nCURRENT DRAFT:\n" + truncate(deliverable, 6000)
                + "\n\nREQUESTED IMPROVEMENTS:\n" + truncate(notes, 2000)
                + "\n\nProduce the improved final deliverable.";
    }

    private String planListing(AgentRecord r) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < r.steps.size(); i++) {
            Step s = r.steps.get(i);
            sb.append(i + 1).append(". ").append(s.title);
            if (s.detail != null && !s.detail.isBlank()) sb.append(" — ").append(s.detail);
            sb.append("\n");
        }
        return sb.toString();
    }

    private String priorResults(AgentRecord r, int beforeIndex) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < beforeIndex && i < r.steps.size(); i++) {
            Step s = r.steps.get(i);
            if (s.status != StepStatus.DONE || s.result == null || s.result.isBlank()) continue;
            sb.append("[Step ").append(i + 1).append(" — ").append(s.title).append("]\n");
            sb.append(truncate(s.result, 1500)).append("\n\n");
        }
        return sb.toString();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        s = s.strip();
        if (s.length() <= max) return s;
        return s.substring(0, max) + "\n…(truncated)";
    }

    // ── Persistence + notify ─────────────────────────────

    private void persistAndNotify(AgentRecord r) {
        if (deleted.contains(r.id)) return; // tombstoned mid-run — drop the late save
        r.touch();
        store.save(r);
        if (listener != null) {
            try {
                listener.accept(r);
            } catch (Exception ignored) {
                // a UI broadcast failure must never derail the worker
            }
        }
    }
}
