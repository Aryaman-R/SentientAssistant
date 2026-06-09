package com.sentient.agent;

import com.google.gson.JsonObject;
import com.sentient.agent.AgentRecord.Status;
import com.sentient.agent.AgentRecord.Step;
import com.sentient.agent.AgentRecord.StepStatus;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hand-rolled smoke tests for the agent runtime. Run as
 * {@code java -cp <classpath> com.sentient.agent.AgentSelfTest}. The project
 * ships no JUnit dependency, so this mirrors {@code MeshSelfTest}: every check
 * uses {@link #require} which throws regardless of the {@code -ea} flag, and the
 * process exit code reflects pass/fail.
 *
 * <p>A deterministic {@link AgentLlm} stub stands in for a live model, so the
 * full lifecycle — plan, execute, summarise, budget abort, cancel, persistence,
 * crash recovery — is verified without any network or API key.
 */
public final class AgentSelfTest {

    private AgentSelfTest() {}

    public static void main(String[] args) {
        try {
            testPlanParsing();
            testHappyPath();
            testTokenAccounting();
            testBudgetAbort();
            testCancelMidRun();
            testDeleteMidRun();
            testShutdownParks();
            testPersistenceReload();
            testCrashRecovery();
            testResumeSkipsDoneSteps();
            testParseCritique();
            testReviewDisabled();
            testReviewAcceptPath();
            testReviewRevisePath();
            testReviewRoundCap();
            testReviewFailureKeepsSummary();
            testReviewBlankRevisionIgnored();
            testReviewCancelDuringReview();
            testReviewClampOnResume();
            testReviewJsonFieldContract();
            System.out.println("[AgentSelfTest] all checks PASSED");
        } catch (AssertionError ae) {
            System.err.println("[AgentSelfTest] FAILED: " + ae.getMessage());
            System.exit(1);
        } catch (Exception e) {
            System.err.println("[AgentSelfTest] ERROR: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            e.printStackTrace(System.err);
            System.exit(2);
        }
    }

    // ── Plan parsing (pure) ──────────────────────────────

    private static void testPlanParsing() {
        List<Step> a = AgentRuntime.parsePlan(
                "1. Research — gather the key facts\n2. Draft: write the section\n3) Review - polish it",
                12, "goal");
        require(a.size() == 3, "three numbered steps parsed");
        require(a.get(0).title.equals("Research"), "title split on em dash");
        require(a.get(0).detail.equals("gather the key facts"), "detail split on em dash");
        require(a.get(1).title.equals("Draft"), "title split on colon");
        require(a.get(2).title.equals("Review"), "title split on hyphen");
        require(a.get(0).id.equals("s1") && a.get(2).id.equals("s3"), "step ids assigned");

        List<Step> bullets = AgentRuntime.parsePlan("- first thing\n* second thing\n• third thing", 12, "g");
        require(bullets.size() == 3, "bullet lists parse too");

        List<Step> capped = AgentRuntime.parsePlan("1. a\n2. b\n3. c\n4. d\n5. e", 3, "g");
        require(capped.size() == 3, "plan capped at maxSteps");

        List<Step> empty = AgentRuntime.parsePlan("the model rambled with no list at all", 12, "my goal");
        require(empty.size() == 1, "fallback to a single step when nothing parses");
        require(empty.get(0).detail.equals("my goal"), "fallback carries the goal");
    }

    // ── Happy path: plan → execute → summarise → DONE ────

    private static void testHappyPath() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            AgentRuntime rt = new AgentRuntime(store, deterministicStub(), r -> {});
            AgentRecord created = rt.create("Write a haiku about CRDTs");
            require(created.id != null, "create returns a record with an id");

            AgentRecord done = awaitTerminal(store, created.id, 10_000);
            require(done != null, "agent reached a terminal state");
            require(done.status == Status.DONE, "happy path ends DONE, was " + done.status + " (" + done.error + ")");
            require(done.steps.size() == 3, "stub plan produced 3 steps");
            for (Step s : done.steps) require(s.status == StepStatus.DONE, "every step DONE");
            require(done.doneSteps() == 3, "doneSteps counts 3");
            require(!done.summary.isBlank(), "final summary written");
            require(done.artefact("summary.md") != null, "summary.md artefact present");
            require(done.artefact("report.md") != null, "report.md artefact present");
            require(done.artefact("report.md").body.contains("Step results"), "report includes step results");
            require(done.endedAt >= done.startedAt && done.startedAt > 0, "timestamps set");
        } finally {
            cleanup(dir);
        }
    }

    private static void testTokenAccounting() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            AgentRuntime rt = new AgentRuntime(store, deterministicStub(), r -> {});
            AgentRecord created = rt.create("Plan a birthday party");
            AgentRecord done = awaitTerminal(store, created.id, 10_000);
            require(done.status == Status.DONE, "completed");
            require(done.tokensUsed > 0, "tokens accumulated");
            require(done.costEst > 0, "cost estimated");
            int stepTokens = 0;
            for (Step s : done.steps) {
                require(s.tokensIn > 0 && s.tokensOut > 0, "per-step token counts recorded");
                stepTokens += s.tokensIn + s.tokensOut;
            }
            // planner + executor(×steps) + summary all counted, so total exceeds the step sum
            require(done.tokensUsed > stepTokens, "total tokens include planning + summary");
        } finally {
            cleanup(dir);
        }
    }

    // ── Budget abort ─────────────────────────────────────

    private static void testBudgetAbort() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            AgentRuntime rt = new AgentRuntime(store, deterministicStub(), r -> {});
            // 5-token cap: planning alone blows past it, so execution aborts on the
            // first budget check.
            AgentRecord created = rt.create("anything", 5, 0, 0);
            AgentRecord done = awaitTerminal(store, created.id, 10_000);
            require(done.status == Status.FAILED, "tiny budget aborts to FAILED, was " + done.status);
            require(done.error != null && done.error.toLowerCase().contains("budget"),
                    "failure reason mentions budget: " + done.error);
            require(done.artefact("report.md") != null, "partial report kept after abort");
        } finally {
            cleanup(dir);
        }
    }

    // ── Cancellation mid-run ─────────────────────────────

    private static void testCancelMidRun() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            CountDownLatch step1Started = new CountDownLatch(1);
            CountDownLatch proceed = new CountDownLatch(1);

            AgentLlm blockingStub = (sys, user) -> {
                if (sys.contains("planning module")) return "1. Only step — do the thing";
                if (sys.contains("execution module")) {
                    step1Started.countDown();
                    proceed.await(5, TimeUnit.SECONDS); // hold inside step 1 until released
                    return "did the thing";
                }
                return "summary";
            };
            AgentRuntime rt = new AgentRuntime(store, blockingStub, r -> {});
            AgentRecord created = rt.create("cancel me");

            require(step1Started.await(5, TimeUnit.SECONDS), "worker entered step 1");
            boolean cancelled = rt.cancel(created.id);
            require(cancelled, "cancel accepted while running");
            proceed.countDown(); // let the blocked step finish; the post-step check trips cancel

            AgentRecord done = awaitTerminal(store, created.id, 10_000);
            require(done.status == Status.CANCELLED, "ends CANCELLED, was " + done.status);
            require(done.endedAt > 0, "cancel sets endedAt");
        } finally {
            cleanup(dir);
        }
    }

    // ── Delete while running: tombstone drops the late save (no resurrection) ──

    private static void testDeleteMidRun() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            CountDownLatch step1Started = new CountDownLatch(1);
            CountDownLatch proceed = new CountDownLatch(1);

            AgentLlm blockingStub = (sys, user) -> {
                if (sys.contains("planning module")) return "1. Only step — do the thing";
                if (sys.contains("execution module")) {
                    step1Started.countDown();
                    proceed.await(5, TimeUnit.SECONDS); // hold inside step 1 until released
                    return "did the thing";
                }
                return "summary";
            };
            AgentRuntime rt = new AgentRuntime(store, blockingStub, r -> {});
            AgentRecord created = rt.create("delete me");

            require(step1Started.await(5, TimeUnit.SECONDS), "worker entered step 1");
            require(rt.delete(created.id), "delete accepted while running");
            require(store.load(created.id) == null, "file gone immediately after delete");

            proceed.countDown(); // let the worker finish; its in-flight saves must NOT recreate the file
            // Poll a 1s window: a tombstoned agent must never be resurrected by a late persist.
            for (int i = 0; i < 20; i++) {
                require(store.load(created.id) == null,
                        "deleted agent stays deleted — late save was tombstoned, not resurrected");
                Thread.sleep(50);
            }
        } finally {
            cleanup(dir);
        }
    }

    // ── shutdown() parks a mid-flight agent as PAUSED for the next boot ──

    private static void testShutdownParks() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            // A record that looks RUNNING at shutdown time (no live worker — we test
            // the parking loop deterministically, mirroring testCrashRecovery).
            AgentRecord r = new AgentRecord();
            r.id = "agt_running";
            r.goal = "long task";
            r.status = Status.RUNNING;
            r.createdAt = System.currentTimeMillis();
            Step s = new Step();
            s.id = "s1"; s.title = "in-flight"; s.status = StepStatus.RUNNING;
            r.steps.add(s);
            store.save(r);

            AgentRuntime rt = new AgentRuntime(store, deterministicStub(), x -> {});
            rt.shutdown();

            AgentRecord parked = store.load("agt_running");
            require(parked != null && parked.status == Status.PAUSED,
                    "shutdown parks a RUNNING agent as PAUSED, was "
                            + (parked == null ? "null" : parked.status));
            require(parked.steps.get(0).status == StepStatus.PENDING,
                    "in-flight step reset to PENDING for resume");
        } finally {
            cleanup(dir);
        }
    }

    // ── Persistence: a fresh store reads the same agent ──

    private static void testPersistenceReload() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            AgentRuntime rt = new AgentRuntime(store, deterministicStub(), r -> {});
            AgentRecord created = rt.create("remember me across a reload");
            AgentRecord done = awaitTerminal(store, created.id, 10_000);
            require(done.status == Status.DONE, "completed before reload");

            // Brand-new store object over the same directory — simulates a restart.
            AgentStore reopened = new AgentStore(dir);
            AgentRecord loaded = reopened.load(created.id);
            require(loaded != null, "agent reloads from disk");
            require(loaded.goal.equals("remember me across a reload"), "goal survived");
            require(loaded.status == Status.DONE, "status survived");
            require(loaded.steps.size() == 3, "steps survived");
            require(!loaded.summary.isBlank(), "summary survived");
            require(reopened.list().size() == 1, "list() sees the one agent");
        } finally {
            cleanup(dir);
        }
    }

    // ── Crash recovery: RUNNING → PAUSED on next boot ────

    private static void testCrashRecovery() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            // Hand-craft a record that looks like it was killed mid-run.
            AgentRecord r = new AgentRecord();
            r.id = "agt_crashed";
            r.goal = "interrupted work";
            r.status = Status.RUNNING;
            r.createdAt = System.currentTimeMillis();
            Step s = new Step();
            s.id = "s1"; s.title = "in-flight"; s.status = StepStatus.RUNNING;
            r.steps.add(s);
            store.save(r);

            AgentRuntime rt = new AgentRuntime(store, deterministicStub(), x -> {});
            int parked = rt.recoverInterrupted();
            require(parked == 1, "one interrupted agent parked");

            AgentRecord after = store.load("agt_crashed");
            require(after.status == Status.PAUSED, "RUNNING flipped to PAUSED");
            require(after.steps.get(0).status == StepStatus.PENDING, "in-flight step reset to PENDING");
        } finally {
            cleanup(dir);
        }
    }

    // ── Resume continues without re-running finished steps ──

    private static void testResumeSkipsDoneSteps() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            AgentRecord r = new AgentRecord();
            r.id = "agt_paused";
            r.goal = "finish what was started";
            r.status = Status.PAUSED;
            r.createdAt = System.currentTimeMillis();
            r.startedAt = r.createdAt;
            Step s1 = new Step();
            s1.id = "s1"; s1.title = "already done"; s1.status = StepStatus.DONE;
            s1.result = "ORIGINAL-RESULT";
            Step s2 = new Step();
            s2.id = "s2"; s2.title = "still pending"; s2.status = StepStatus.PENDING;
            r.steps.add(s1);
            r.steps.add(s2);
            store.save(r);

            AgentRuntime rt = new AgentRuntime(store, deterministicStub(), x -> {});
            require(rt.resume("agt_paused"), "resume accepted for a paused agent");

            AgentRecord done = awaitTerminal(store, "agt_paused", 10_000);
            require(done.status == Status.DONE, "resumed agent completes, was " + done.status);
            require(done.steps.get(0).result.equals("ORIGINAL-RESULT"),
                    "finished step was NOT re-executed (result unchanged)");
            require(done.steps.get(1).status == StepStatus.DONE, "pending step now done");
            require(!done.summary.isBlank(), "summary produced on resume");

            require(!rt.resume("agt_paused"), "resume refused once terminal");
        } finally {
            cleanup(dir);
        }
    }

    // ── Self-review: critic verdict parsing (pure) ───────

    private static void testParseCritique() {
        require(!AgentRuntime.parseCritique("VERDICT: REVISE\n- fix the intro").accept, "explicit REVISE → revise");
        require(AgentRuntime.parseCritique("VERDICT: ACCEPT\nlooks good").accept, "explicit ACCEPT → accept");
        require(!AgentRuntime.parseCritique("verdict:revise (lowercase, no space)").accept, "verdict match is case/space tolerant");
        require(!AgentRuntime.parseCritique("VERDICT : REVISE\n- detail").accept, "stray space before the colon still parses as REVISE");
        require(!AgentRuntime.parseCritique("- VERDICT: REVISE").accept, "a bulleted verdict line parses as REVISE");
        require(AgentRuntime.parseCritique("the model forgot to emit a verdict").accept, "no verdict defaults to accept (don't burn budget)");
        require(AgentRuntime.parseCritique("I think the verdict: revise it later, but it's fine.").accept,
                "verdict mentioned mid-prose does NOT false-trigger a rewrite (anchored to line start)");
        require(AgentRuntime.parseCritique(null).accept, "null defaults to accept");
        AgentRuntime.Critique c = AgentRuntime.parseCritique("VERDICT: REVISE\n- add a comparison table");
        require(c.notes.contains("comparison table"), "improvement notes preserved");
        require(!c.notes.toUpperCase().contains("VERDICT"), "verdict line stripped out of the notes");
    }

    // ── Self-review: disabled (maxReviewRounds = 0) ──────

    private static void testReviewDisabled() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            AtomicInteger criticCalls = new AtomicInteger(0);
            AgentLlm stub = (sys, user) -> {
                if (sys.contains("planning module")) return "1. Only step — do it";
                if (sys.contains("execution module")) return "did it";
                if (sys.contains("wrapping up")) return "DRAFT-SUMMARY";
                if (sys.contains("quality reviewer")) { criticCalls.incrementAndGet(); return "VERDICT: REVISE\n- x"; }
                return "ok";
            };
            AgentRuntime rt = new AgentRuntime(store, stub, r -> {});
            AgentRecord done = awaitTerminal(store, rt.create("goal", 0, 0, 0, 0).id, 10_000);
            require(done.status == Status.DONE, "completes with review disabled");
            require(done.maxReviewRounds == 0, "maxReviewRounds 0 honored");
            require(done.reviewRounds == 0, "no review rounds ran");
            require(criticCalls.get() == 0, "critic never called when disabled");
            require(done.summary.contains("DRAFT-SUMMARY"), "summary is the un-reviewed draft");
            require(done.artefact("critique-1.md") == null, "no critique artefact when disabled");
        } finally {
            cleanup(dir);
        }
    }

    // ── Self-review: critic accepts → no revision ────────

    private static void testReviewAcceptPath() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            AgentLlm stub = (sys, user) -> {
                if (sys.contains("planning module")) return "1. Only step — do it";
                if (sys.contains("execution module")) return "did it";
                if (sys.contains("wrapping up")) return "DRAFT-SUMMARY";
                if (sys.contains("quality reviewer")) return "VERDICT: ACCEPT\nComplete and clear.";
                if (sys.contains("revising a deliverable")) return "SHOULD-NOT-RUN";
                return "ok";
            };
            AgentRuntime rt = new AgentRuntime(store, stub, r -> {});
            AgentRecord done = awaitTerminal(store, rt.create("goal", 0, 0, 0, 1).id, 10_000);
            require(done.status == Status.DONE, "completes");
            require(done.reviewRounds == 1, "one review round ran");
            require(done.summary.contains("DRAFT-SUMMARY"), "accepted draft kept as the final summary");
            require(!done.summary.contains("SHOULD-NOT-RUN"), "reviser not invoked on accept");
            require(done.artefact("critique-1.md") != null, "critique artefact saved");
            require(done.artefact("draft-1.md") == null, "no pre-revision draft saved when accepted");
        } finally {
            cleanup(dir);
        }
    }

    // ── Self-review: critic revises → reviser improves ───

    private static void testReviewRevisePath() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            AgentLlm stub = (sys, user) -> {
                if (sys.contains("planning module")) return "1. Only step — do it";
                if (sys.contains("execution module")) return "did it";
                if (sys.contains("wrapping up")) return "DRAFT-SUMMARY";
                if (sys.contains("quality reviewer")) return "VERDICT: REVISE\n- add a concrete example";
                if (sys.contains("revising a deliverable")) return "REVISED-FINAL";
                return "ok";
            };
            AgentRuntime rt = new AgentRuntime(store, stub, r -> {});
            AgentRecord done = awaitTerminal(store, rt.create("goal", 0, 0, 0, 1).id, 10_000);
            require(done.status == Status.DONE, "completes");
            require(done.reviewRounds == 1, "one review round ran");
            require(done.summary.contains("REVISED-FINAL"), "revised text became the final summary");
            require(done.artefact("critique-1.md") != null, "critique artefact saved");
            require(done.artefact("draft-1.md") != null, "pre-revision draft saved for the audit trail");
            require(done.artefact("draft-1.md").body.contains("DRAFT-SUMMARY"), "draft holds the pre-revision text");
            require(done.artefact("summary.md").body.contains("REVISED-FINAL"), "summary.md artefact updated to the revision");
        } finally {
            cleanup(dir);
        }
    }

    // ── Self-review: round cap (request 5, ceiling 3) ────

    private static void testReviewRoundCap() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            AtomicInteger criticCalls = new AtomicInteger(0);
            AtomicInteger reviserCalls = new AtomicInteger(0);
            AgentLlm stub = (sys, user) -> {
                if (sys.contains("planning module")) return "1. Only step — do it";
                if (sys.contains("execution module")) return "did it";
                if (sys.contains("wrapping up")) return "DRAFT-SUMMARY";
                if (sys.contains("quality reviewer")) { criticCalls.incrementAndGet(); return "VERDICT: REVISE\n- keep going"; }
                if (sys.contains("revising a deliverable")) return "REVISION-" + reviserCalls.incrementAndGet();
                return "ok";
            };
            AgentRuntime rt = new AgentRuntime(store, stub, r -> {});
            // Request 5 rounds; the hard ceiling clamps it to MAX_REVIEW_ROUNDS at create time.
            AgentRecord created = rt.create("goal", 0, 0, 0, 5);
            require(created.maxReviewRounds == AgentRuntime.MAX_REVIEW_ROUNDS, "requested 5 clamped to the ceiling at create");
            AgentRecord done = awaitTerminal(store, created.id, 10_000);
            require(done.status == Status.DONE, "completes even when the critic never accepts");
            require(done.reviewRounds == AgentRuntime.MAX_REVIEW_ROUNDS, "rounds stop at the ceiling");
            require(criticCalls.get() == AgentRuntime.MAX_REVIEW_ROUNDS, "critic called exactly ceiling times");
            require(reviserCalls.get() == AgentRuntime.MAX_REVIEW_ROUNDS, "reviser called exactly ceiling times");
            require(done.summary.contains("REVISION-" + AgentRuntime.MAX_REVIEW_ROUNDS), "final summary is the last revision");
            require(done.artefact("critique-" + AgentRuntime.MAX_REVIEW_ROUNDS + ".md") != null, "last critique artefact present");
            require(done.artefact("critique-" + (AgentRuntime.MAX_REVIEW_ROUNDS + 1) + ".md") == null, "no critique beyond the ceiling");
        } finally {
            cleanup(dir);
        }
    }

    // ── Self-review: a failed critic call never loses the summary ──

    private static void testReviewFailureKeepsSummary() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            AgentLlm stub = (sys, user) -> {
                if (sys.contains("planning module")) return "1. Only step — do it";
                if (sys.contains("execution module")) return "did it";
                if (sys.contains("wrapping up")) return "DRAFT-SUMMARY";
                if (sys.contains("quality reviewer")) throw new RuntimeException("critic engine down");
                return "ok";
            };
            AgentRuntime rt = new AgentRuntime(store, stub, r -> {});
            AgentRecord done = awaitTerminal(store, rt.create("goal", 0, 0, 0, 1).id, 10_000);
            require(done.status == Status.DONE, "agent still completes when the review call fails");
            require(done.summary.contains("DRAFT-SUMMARY"), "the accepted summary is kept when review fails");
        } finally {
            cleanup(dir);
        }
    }

    // ── Self-review: a blank revision is ignored ─────────

    private static void testReviewBlankRevisionIgnored() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            AgentLlm stub = (sys, user) -> {
                if (sys.contains("planning module")) return "1. Only step — do it";
                if (sys.contains("execution module")) return "did it";
                if (sys.contains("wrapping up")) return "DRAFT-SUMMARY";
                if (sys.contains("quality reviewer")) return "VERDICT: REVISE\n- tighten it up";
                if (sys.contains("revising a deliverable")) return "   "; // blank — must be ignored
                return "ok";
            };
            AgentRuntime rt = new AgentRuntime(store, stub, r -> {});
            AgentRecord done = awaitTerminal(store, rt.create("goal", 0, 0, 0, 1).id, 10_000);
            require(done.status == Status.DONE, "completes");
            require(done.reviewRounds == 1, "the round still counts");
            require(done.summary.contains("DRAFT-SUMMARY"), "a blank revision does NOT overwrite the good summary");
            require(done.artefact("draft-1.md") != null, "pre-revision draft still saved");
            require(done.artefact("summary.md").body.contains("DRAFT-SUMMARY"), "summary.md kept the non-blank draft");
        } finally {
            cleanup(dir);
        }
    }

    // ── Self-review: a cancel landing during review wins ──

    private static void testReviewCancelDuringReview() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            CountDownLatch criticStarted = new CountDownLatch(1);
            CountDownLatch proceed = new CountDownLatch(1);
            AgentLlm stub = (sys, user) -> {
                if (sys.contains("planning module")) return "1. Only step — do it";
                if (sys.contains("execution module")) return "did it";
                if (sys.contains("wrapping up")) return "DRAFT-SUMMARY";
                if (sys.contains("quality reviewer")) {
                    criticStarted.countDown();
                    try { proceed.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    return "VERDICT: REVISE\n- keep going";
                }
                return "REVISED";
            };
            AgentRuntime rt = new AgentRuntime(store, stub, r -> {});
            AgentRecord created = rt.create("cancel during review", 0, 0, 0, 1);

            require(criticStarted.await(5, TimeUnit.SECONDS), "worker reached the critic call");
            require(rt.cancel(created.id), "cancel accepted while reviewing");
            proceed.countDown(); // let the critic return; the post-review check must trip cancel

            AgentRecord done = awaitTerminal(store, created.id, 10_000);
            require(done.status == Status.CANCELLED, "cancel during review ends CANCELLED, not DONE — was " + done.status);
            require(done.endedAt > 0, "cancel sets endedAt");
            require(done.summary.contains("DRAFT-SUMMARY"), "the accepted summary is preserved on cancel");
        } finally {
            cleanup(dir);
        }
    }

    // ── Self-review: the in-loop round clamp holds on resume ──
    // create() clamps maxReviewRounds, but a hand-edited / older persisted record
    // can carry a larger value; the clamp inside reviewAndRevise must still bound it.

    private static void testReviewClampOnResume() throws Exception {
        Path dir = Files.createTempDirectory("agent-test-");
        try {
            AgentStore store = new AgentStore(dir);
            AtomicInteger criticCalls = new AtomicInteger(0);
            AgentLlm stub = (sys, user) -> {
                if (sys.contains("wrapping up")) return "DRAFT-SUMMARY";
                if (sys.contains("quality reviewer")) { criticCalls.incrementAndGet(); return "VERDICT: REVISE\n- more"; }
                if (sys.contains("revising a deliverable")) return "REV-" + criticCalls.get();
                return "ok";
            };
            AgentRuntime rt = new AgentRuntime(store, stub, x -> {});

            AgentRecord r = new AgentRecord();
            r.id = "agt_clamp";
            r.goal = "finish then over-review";
            r.status = Status.PAUSED;
            r.createdAt = System.currentTimeMillis();
            r.startedAt = r.createdAt;
            r.maxReviewRounds = 9; // above the ceiling, bypassing create()'s clamp
            Step s1 = new Step();
            s1.id = "s1"; s1.title = "already done"; s1.status = StepStatus.DONE; s1.result = "R";
            r.steps.add(s1);
            store.save(r);

            require(rt.resume("agt_clamp"), "resume accepted");
            AgentRecord done = awaitTerminal(store, "agt_clamp", 10_000);
            require(done.status == Status.DONE, "resumed agent completes, was " + done.status);
            require(done.maxReviewRounds == 9, "the field itself is left unchanged on resume");
            require(done.reviewRounds == AgentRuntime.MAX_REVIEW_ROUNDS, "the in-loop clamp caps rounds at the ceiling despite field=9");
            require(criticCalls.get() == AgentRuntime.MAX_REVIEW_ROUNDS, "critic ran exactly ceiling times");
        } finally {
            cleanup(dir);
        }
    }

    // ── Serialisation contract: summaryJson omits, fullJson includes ──

    private static void testReviewJsonFieldContract() {
        AgentRecord r = new AgentRecord();
        r.id = "x"; r.goal = "g"; r.maxReviewRounds = 2; r.reviewRounds = 1;
        JsonObject s = r.summaryJson();
        JsonObject f = r.fullJson();
        require(!s.has("maxReviewRounds") && !s.has("reviewRounds"),
                "summaryJson (WS push / cards) stays compact — no review fields");
        require(f.has("maxReviewRounds") && f.has("reviewRounds"),
                "fullJson (detail view) carries the review fields the UI reads");
        require(f.get("maxReviewRounds").getAsInt() == 2 && f.get("reviewRounds").getAsInt() == 1,
                "review field values serialise correctly");
    }

    // ── Helpers ──────────────────────────────────────────

    /** Deterministic LLM: branches on which prompt it's handed. */
    private static AgentLlm deterministicStub() {
        return (sys, user) -> {
            if (sys.contains("planning module")) {
                return "1. Research — gather the key facts\n"
                        + "2. Draft — write it up\n"
                        + "3. Review — polish the result";
            }
            if (sys.contains("execution module")) {
                return "Completed the work for this step.\n\nDetails: lorem ipsum dolor sit amet.";
            }
            if (sys.contains("wrapping up")) {
                return "## Summary\n\nEverything is done.";
            }
            return "ok";
        };
    }

    private static AgentRecord awaitTerminal(AgentStore store, String id, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            AgentRecord r = store.load(id);
            if (r != null && r.isTerminal()) return r;
            Thread.sleep(25);
        }
        return store.load(id); // last known state, for a useful assertion message
    }

    private static void cleanup(Path dir) {
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static void require(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
}
