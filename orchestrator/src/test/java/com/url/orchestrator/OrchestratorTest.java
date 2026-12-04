package com.url.orchestrator;

import com.url.orchestrator.core.Agent;
import com.url.orchestrator.core.AgentOutput;
import com.url.orchestrator.core.Gate;
import com.url.orchestrator.core.Model.GateResult;
import com.url.orchestrator.core.Model.NonRetryableException;
import com.url.orchestrator.core.Model.Phase;
import com.url.orchestrator.core.Model.Risk;
import com.url.orchestrator.core.Model.RunStatus;
import com.url.orchestrator.core.Model.StageStatus;
import com.url.orchestrator.core.Orchestrator;
import com.url.orchestrator.core.Orchestrator.RunResult;
import com.url.orchestrator.core.Pipeline;
import com.url.orchestrator.core.Stage;
import com.url.orchestrator.core.StageContext;
import com.url.orchestrator.governance.Approvals;
import com.url.orchestrator.governance.Policies;
import com.url.orchestrator.observability.AuditLog;
import com.url.orchestrator.observability.RunMetrics;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Engine behaviour tests. Dependency-free on purpose (same reason as the engine): run with
 * {@code orchestrator/test.ps1} or {@code orchestrator/test.sh}. Each public method named
 * {@code test*} is one case; a failed check throws.
 */
public final class OrchestratorTest {

    // ------------------------------------------------------------------ fixtures

    private Path root;
    private final Map<String, Approvals.Outcome> decisions = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
    private final List<String> events = Collections.synchronizedList(new ArrayList<>());

    private final Approvals.Gateway gateway = r -> {
        Approvals.Outcome o = decisions.get(r.key());
        return o == null ? Approvals.Decision.pending() : new Approvals.Decision(o, "tester", "");
    };

    private int calls(String id) {
        return calls.computeIfAbsent(id, k -> new AtomicInteger()).get();
    }

    /** An agent that records its invocation and runs the supplied body. */
    private Agent agent(String id, Function<StageContext, AgentOutput> body) {
        return new Agent() {
            public String name() {
                return id + "-agent";
            }

            public AgentOutput run(StageContext ctx) throws Exception {
                calls.computeIfAbsent(id, k -> new AtomicInteger()).incrementAndGet();
                events.add("run:" + id);
                try {
                    return body.apply(ctx);
                } catch (Sneaky s) {
                    throw s.cause;
                }
            }
        };
    }

    private Agent ok(String id) {
        return agent(id, ctx -> AgentOutput.of(id + " ok").put(id + ".out", id + "-value"));
    }

    private static final class Sneaky extends RuntimeException {
        final Exception cause;

        Sneaky(Exception cause) {
            this.cause = cause;
        }
    }

    private static Sneaky fail(Exception e) {
        return new Sneaky(e);
    }

    private static Pipeline pipeline(Stage... stages) {
        return pipeline(Map.of(), stages);
    }

    private static Pipeline pipeline(Map<String, Stage> dynamic, Stage... stages) {
        return new Pipeline() {
            public String name() {
                return "test";
            }

            public List<Stage> stages() {
                return List.of(stages);
            }

            public Stage dynamicStage(String id) {
                return dynamic.get(id);
            }
        };
    }

    private Orchestrator orchestrator(Pipeline p) {
        Orchestrator.Settings s = new Orchestrator.Settings();
        s.console = line -> { };
        s.maxRunDuration = Duration.ofSeconds(30);
        return new Orchestrator(p, Policies.defaults(), gateway, root, root.resolve("runs"), s);
    }

    private RunResult start(Pipeline p, Map<String, String> seeds) {
        return orchestrator(p).start("r1", seeds);
    }

    private RunResult resume(Pipeline p, Map<String, String> seeds) {
        return orchestrator(p).resume("r1", seeds);
    }

    // ------------------------------------------------------------------ graph execution

    public void testParallelBranchesRunConcurrentlyAndJoin() {
        CountDownLatch bothStarted = new CountDownLatch(2);
        Function<String, Agent> branch = id -> agent(id, ctx -> {
            bothStarted.countDown();
            try {
                // Each branch waits for the other: this only completes if they truly overlap.
                check(bothStarted.await(5, TimeUnit.SECONDS), "branches did not run in parallel");
            } catch (InterruptedException e) {
                throw fail(e);
            }
            return AgentOutput.of(id).put(id + ".out", id);
        });
        RunResult r = start(pipeline(
                Stage.builder("a", Phase.REQUIREMENTS, ok("a")).build(),
                Stage.builder("b", Phase.TESTING, branch.apply("b")).after("a").build(),
                Stage.builder("c", Phase.TESTING, branch.apply("c")).after("a").build(),
                Stage.builder("d", Phase.RELEASE, ok("d")).after("b", "c").reads("b.out", "c.out").build()), Map.of());
        equal(RunStatus.SUCCEEDED, r.status(), "run status");
        check(events.indexOf("run:d") > events.indexOf("run:b") && events.indexOf("run:d") > events.indexOf("run:c"), "join ran early: " + events);
        check(events.indexOf("run:a") == 0, "a must run first: " + events);
    }

    public void testCycleIsRejected() {
        try {
            start(pipeline(
                    Stage.builder("a", Phase.DESIGN, ok("a")).after("b").build(),
                    Stage.builder("b", Phase.DESIGN, ok("b")).after("a").build()), Map.of());
            throw new AssertionError("cycle accepted");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().contains("cycle"), expected.getMessage());
        }
    }

    // ------------------------------------------------------------------ retries, fallback, rollback

    public void testBoundedRetryRecoversAndIsMeasured() {
        AtomicInteger n = new AtomicInteger();
        RunResult r = start(pipeline(Stage.builder("flaky", Phase.TESTING, agent("flaky", ctx -> {
            if (n.incrementAndGet() < 3) {
                throw fail(new Exception("transient"));
            }
            return AgentOutput.of("third time");
        })).retries(3, 1).build()), Map.of());
        equal(RunStatus.SUCCEEDED, r.status(), "status");
        equal(3, calls("flaky"), "attempts");
        equal(2, r.metrics().get("retries"), "retries metric");
        equal(1, r.metrics().get("recoveries"), "recoveries metric");
    }

    public void testRetriesAreBounded() {
        RunResult r = start(pipeline(Stage.builder("bad", Phase.TESTING,
                agent("bad", ctx -> { throw fail(new Exception("always")); })).retries(3, 1).build()), Map.of());
        equal(3, calls("bad"), "attempts must stop at the bound");
        equal(StageStatus.FAILED, r.statusOf("bad"), "stage");
        equal(RunStatus.ROLLED_BACK, r.status(), "critical failure → rollback");
    }

    public void testNonRetryableSkipsRetriesAndFallbackNeedsWaiver() {
        Agent primary = agent("p", ctx -> { throw fail(new NonRetryableException("tool missing")); });
        Stage s = Stage.builder("t", Phase.TESTING, primary).retries(3, 1).fallback(agent("fb", ctx -> AgentOutput.of("degraded").put("t.result", "fb"))).build();

        RunResult pending = start(pipeline(s), Map.of());
        equal(1, calls("p"), "non-retryable must not retry");
        equal(RunStatus.AWAITING_APPROVAL, pending.status(), "waiver pending halts safely");

        decisions.put("t.waiver", Approvals.Outcome.APPROVED);
        RunResult waived = resume(pipeline(s), Map.of());
        equal(RunStatus.SUCCEEDED, waived.status(), "waived run");
        equal(StageStatus.WAIVED, waived.statusOf("t"), "stage is WAIVED, not SUCCEEDED");
    }

    public void testRejectedWaiverFailsTheRun() {
        decisions.put("t.waiver", Approvals.Outcome.REJECTED);
        RunResult r = start(pipeline(Stage.builder("t", Phase.TESTING,
                agent("p", ctx -> { throw fail(new NonRetryableException("x")); }))
                .fallback(agent("fb", ctx -> AgentOutput.of("degraded"))).build()), Map.of());
        equal(StageStatus.FAILED, r.statusOf("t"), "stage");
        equal(RunStatus.ROLLED_BACK, r.status(), "run");
    }

    public void testCriticalFailureRollsBackCompletedStagesInReverseOrder() {
        List<String> undone = Collections.synchronizedList(new ArrayList<>());
        RunResult r = start(pipeline(
                Stage.builder("one", Phase.IMPLEMENTATION, ok("one")).rollback(ctx -> undone.add("one")).build(),
                Stage.builder("two", Phase.IMPLEMENTATION, ok("two")).after("one").rollback(ctx -> undone.add("two")).build(),
                Stage.builder("three", Phase.TESTING, agent("three", ctx -> { throw fail(new NonRetryableException("tests failed")); }))
                        .after("two").build(),
                Stage.builder("four", Phase.RELEASE, ok("four")).after("three").build()), Map.of());
        equal(RunStatus.ROLLED_BACK, r.status(), "run");
        equal(List.of("two", "one"), undone, "reverse completion order");
        equal(StageStatus.ROLLED_BACK, r.statusOf("one"), "one");
        equal(StageStatus.STOPPED, r.statusOf("four"), "downstream never attempted");
        equal(0, calls("four"), "four calls");
    }

    public void testNonCriticalFailureSkipsDependentsWithoutRollback() {
        List<String> undone = new ArrayList<>();
        RunResult r = start(pipeline(
                Stage.builder("a", Phase.IMPLEMENTATION, ok("a")).rollback(ctx -> undone.add("a")).build(),
                Stage.builder("opt", Phase.DOCUMENTATION, agent("opt", ctx -> { throw fail(new NonRetryableException("x")); })).after("a").nonCritical().build(),
                Stage.builder("after-opt", Phase.DOCUMENTATION, ok("after-opt")).after("opt").build(),
                Stage.builder("other", Phase.TESTING, ok("other")).after("a").build()), Map.of());
        equal(RunStatus.FAILED, r.status(), "run");
        equal(StageStatus.SKIPPED, r.statusOf("after-opt"), "dependent skipped");
        equal(StageStatus.SUCCEEDED, r.statusOf("other"), "independent branch still ran");
        check(undone.isEmpty(), "no rollback for non-critical failure");
    }

    public void testExitGateFailureIsRetried() {
        AtomicInteger n = new AtomicInteger();
        RunResult r = start(pipeline(Stage.builder("g", Phase.DESIGN,
                agent("g", ctx -> n.incrementAndGet() == 1 ? AgentOutput.of("empty") : AgentOutput.of("full").put("g.doc", "x")))
                .exit(Gate.produces("g.doc")).retries(2, 1).build()), Map.of());
        equal(RunStatus.SUCCEEDED, r.status(), "status");
        equal(2, calls("g"), "second attempt satisfied the gate");
    }

    public void testEntryGateBlocksExecution() {
        RunResult r = start(pipeline(Stage.builder("e", Phase.DESIGN, ok("e")).reads("input.missing")
                .entry(Gate.requires("input.missing")).build()), Map.of());
        equal(StageStatus.FAILED, r.statusOf("e"), "stage");
        equal(0, calls("e"), "agent must not run when an entry gate fails");
    }

    // ------------------------------------------------------------------ governance

    public void testHighRiskStageWaitsForHumanThenResumes() {
        Stage a = Stage.builder("a", Phase.DESIGN, ok("a")).build();
        Stage risky = Stage.builder("deploy", Phase.RELEASE, ok("deploy")).after("a").risk(Risk.HIGH).build();
        RunResult first = start(pipeline(a, risky), Map.of());
        equal(RunStatus.AWAITING_APPROVAL, first.status(), "halts at checkpoint");
        equal(0, calls("deploy"), "high-risk action must not run before approval");

        decisions.put("deploy", Approvals.Outcome.APPROVED);
        RunResult second = resume(pipeline(a, risky), Map.of());
        equal(RunStatus.SUCCEEDED, second.status(), "after approval");
        equal(1, calls("a"), "completed upstream work is not redone on resume");
        equal(1, calls("deploy"), "deploy ran once");
    }

    public void testRejectedApprovalNeverRunsTheAction() {
        decisions.put("deploy", Approvals.Outcome.REJECTED);
        RunResult r = start(pipeline(Stage.builder("deploy", Phase.RELEASE, ok("deploy")).preApproval().build()), Map.of());
        equal(StageStatus.FAILED, r.statusOf("deploy"), "stage");
        equal(0, calls("deploy"), "calls");
    }

    public void testSecretInOutputIsBlockedAndStageCompensated() {
        List<String> undone = new ArrayList<>();
        RunResult r = start(pipeline(Stage.builder("leak", Phase.IMPLEMENTATION,
                agent("leak", ctx -> AgentOutput.of("oops").put("leak.cfg", "key=AKIAABCDEFGHIJKLMNOP")))
                .rollback(ctx -> undone.add("leak")).build()), Map.of());
        equal(StageStatus.FAILED, r.statusOf("leak"), "stage");
        check(r.stages().get(0).detail().contains("secret-leak"), r.stages().get(0).detail());
        check(!r.stages().get(0).detail().contains("AKIAABCDEFGHIJKLMNOP"), "the secret itself must not be echoed");
        equal(List.of("leak"), undone, "stage compensated");
    }

    public void testAgentCannotWriteOutsideItsNamespace() {
        RunResult r = start(pipeline(Stage.builder("rogue", Phase.DESIGN,
                agent("rogue", ctx -> AgentOutput.of("x").put("release.approved", "true"))).retries(3, 1).build()), Map.of());
        equal(StageStatus.FAILED, r.statusOf("rogue"), "stage");
        equal(1, calls("rogue"), "boundary violations are not retried");
    }

    public void testAgentCannotReadUndeclaredContext() {
        RunResult r = start(pipeline(Stage.builder("snoop", Phase.DESIGN,
                agent("snoop", ctx -> AgentOutput.of(ctx.read("input.secret")))).build()), Map.of("input.secret", "s"));
        equal(StageStatus.FAILED, r.statusOf("snoop"), "stage");
        check(r.stages().get(0).detail().contains("Autonomy boundary"), r.stages().get(0).detail());
    }

    public void testWriteOutsideDeclaredScopeIsBlocked() throws Exception {
        Path outside = root.resolve("src/Hack.java");
        Files.createDirectories(outside.getParent());
        Files.writeString(outside, "class Hack {}");
        RunResult r = start(pipeline(Stage.builder("w", Phase.IMPLEMENTATION,
                agent("w", ctx -> AgentOutput.of("wrote").artifact(outside))).build()), Map.of());
        equal(StageStatus.FAILED, r.statusOf("w"), "undeclared write");
        check(r.stages().get(0).detail().contains("compliance"), r.stages().get(0).detail());
    }

    public void testKillSwitchSafeStopsWithoutRollback() {
        List<String> undone = new ArrayList<>();
        RunResult r = start(pipeline(
                Stage.builder("a", Phase.IMPLEMENTATION, agent("a", ctx -> {
                    try {
                        Files.writeString(ctx.runDir().resolve(Orchestrator.STOP_FILE), "stop");
                    } catch (Exception e) {
                        throw fail(e);
                    }
                    return AgentOutput.of("a");
                })).rollback(ctx -> undone.add("a")).build(),
                Stage.builder("b", Phase.TESTING, ok("b")).after("a").build()), Map.of());
        equal(RunStatus.SAFE_STOPPED, r.status(), "run");
        equal(StageStatus.SUCCEEDED, r.statusOf("a"), "in-flight stage finished");
        equal(StageStatus.STOPPED, r.statusOf("b"), "b not started");
        check(undone.isEmpty(), "safe-stop must not roll back");
    }

    // ------------------------------------------------------------------ re-planning

    public void testAgentCanInsertPermittedStage() {
        Stage review = Stage.builder("review", Phase.DESIGN, ok("review")).after("plan").build();
        RunResult r = start(pipeline(Map.of("review", review),
                Stage.builder("plan", Phase.DESIGN, agent("plan", ctx -> AgentOutput.of("p")
                        .addStage("review", "protected area", "build")
                        .addStage("not-allowed", "agent invented a stage", "build"))).build(),
                Stage.builder("build", Phase.IMPLEMENTATION, ok("build")).after("plan").build()), Map.of());
        equal(RunStatus.SUCCEEDED, r.status(), "run");
        check(events.indexOf("run:review") >= 0 && events.indexOf("run:review") < events.indexOf("run:build"), "review gates build: " + events);
        check(r.stages().stream().noneMatch(s -> s.id().equals("not-allowed")), "unknown dynamic stage must be rejected");
    }

    public void testResumeWithUnchangedInputsReusesEverything() {
        Pipeline p = chain();
        equal(RunStatus.SUCCEEDED, start(p, Map.of("input.x", "1")).status(), "first");
        RunResult again = resume(p, Map.of("input.x", "1"));
        equal(RunStatus.SUCCEEDED, again.status(), "second");
        equal(1, calls("a"), "a");
        equal(1, calls("c"), "c");
    }

    public void testChangedUpstreamInputRePlansDownstream() {
        Pipeline p = chain();
        start(p, Map.of("input.x", "1"));
        RunResult r = resume(p, Map.of("input.x", "2"));
        equal(RunStatus.SUCCEEDED, r.status(), "run");
        equal(2, calls("a"), "a re-ran");
        equal(2, calls("b"), "b re-ran because a's output changed");
        equal(2, calls("c"), "c re-ran");
        check(((Number) r.metrics().get("replans")).intValue() >= 1, "replans counted");
    }

    public void testUpstreamChangeWithIdenticalOutputReusesDownstream() {
        Pipeline p = chain();
        start(p, Map.of("input.x", "1"));
        RunResult r = resume(p, Map.of("input.x", "1 "));   // a trims, so its output is unchanged
        equal(2, calls("a"), "a re-ran on changed input");
        equal(1, calls("b"), "b reused: its inputs did not change");
        equal(1, calls("c"), "c reused");
        equal(RunStatus.SUCCEEDED, r.status(), "run");
    }

    private Pipeline chain() {
        return pipeline(
                Stage.builder("a", Phase.REQUIREMENTS, agent("a", ctx -> AgentOutput.of("a").put("a.out", ctx.read("input.x").trim())))
                        .reads("input.x").build(),
                Stage.builder("b", Phase.DESIGN, agent("b", ctx -> AgentOutput.of("b").put("b.out", "b(" + ctx.read("a.out") + ")")))
                        .after("a").reads("a.out").build(),
                Stage.builder("c", Phase.TESTING, agent("c", ctx -> AgentOutput.of("c").put("c.out", ctx.read("b.out"))))
                        .after("b").reads("b.out").build());
    }

    // ------------------------------------------------------------------ observability

    public void testAuditChainDetectsTamperingAndBlocksResume() throws Exception {
        decisions.clear();
        Stage s = Stage.builder("x", Phase.RELEASE, ok("x")).risk(Risk.HIGH).build();
        start(pipeline(s), Map.of());
        Path log = root.resolve("runs/r1/" + AuditLog.FILE_NAME);
        check(AuditLog.verify(log).intact(), "fresh chain intact");
        List<String> lines = new ArrayList<>(Files.readAllLines(log, StandardCharsets.UTF_8));
        lines.set(1, lines.get(1).replace("orchestrator", "0rchestrator"));
        Files.write(log, lines, StandardCharsets.UTF_8);
        AuditLog.Verification v = AuditLog.verify(log);
        check(!v.intact(), "tampering must be detected");
        check(v.detail().contains("line 2"), v.detail());
        try {
            resume(pipeline(s), Map.of());
            throw new AssertionError("resume on a broken audit trail must be refused");
        } catch (IllegalStateException expected) {
            check(expected.getMessage().contains("audit"), expected.getMessage());
        }
    }

    public void testAuditRecordsLineageAndApprovals() throws Exception {
        decisions.put("d", Approvals.Outcome.APPROVED);
        start(pipeline(Stage.builder("d", Phase.DESIGN, agent("d", ctx ->
                AgentOutput.of("d").put("d.choice", "x").decide("Pick x", "cheapest", "input.req"))).reads("input.req").preApproval().build()),
                Map.of("input.req", "r"));
        String audit = Files.readString(root.resolve("runs/r1/" + AuditLog.FILE_NAME));
        check(audit.contains("\"APPROVAL_GRANTED\"") && audit.contains("human:tester"), "approval attributed to a human");
        check(audit.contains("input.req@v1 (from human)"), "decision lineage pins input version");
        String lineage = Files.readString(root.resolve("runs/r1/lineage.md"));
        check(lineage.contains("Pick x"), lineage);
    }

    public void testMetricsAggregateAcrossSessions() {
        start(pipeline(Stage.builder("bad", Phase.TESTING, agent("bad", ctx -> { throw fail(new NonRetryableException("x")); })).build()), Map.of());
        new Orchestrator(pipeline(Stage.builder("bad", Phase.TESTING, ok("bad")).build()), Policies.defaults(), gateway,
                root, root.resolve("runs"), quiet()).start("r2", Map.of());
        Map<String, Object> agg = RunMetrics.aggregate(root.resolve("runs"));
        equal(2, agg.get("sessions"), "sessions");
        equal(0.5, agg.get("successRate"), "success rate");
        check(((Number) agg.get("pipelineMttrMs")).longValue() >= 0, "pipeline MTTR computed");
        check(((List<?>) agg.get("unrecoveredPipelines")).isEmpty(), "pipeline recovered");
    }

    private static Orchestrator.Settings quiet() {
        Orchestrator.Settings s = new Orchestrator.Settings();
        s.console = line -> { };
        return s;
    }

    // ------------------------------------------------------------------ runner

    public static void main(String[] args) throws Exception {
        int passed = 0;
        List<String> failures = new ArrayList<>();
        Method[] methods = OrchestratorTest.class.getDeclaredMethods();
        java.util.Arrays.sort(methods, java.util.Comparator.comparing(Method::getName));
        for (Method m : methods) {
            if (!m.getName().startsWith("test")) {
                continue;
            }
            OrchestratorTest t = new OrchestratorTest();
            t.root = Files.createTempDirectory("orch-test");
            try {
                m.invoke(t);
                passed++;
                System.out.println("  PASS " + m.getName());
            } catch (java.lang.reflect.InvocationTargetException e) {
                failures.add(m.getName() + ": " + e.getCause());
                System.out.println("  FAIL " + m.getName() + " — " + e.getCause());
            }
        }
        passed += AgentTest.runAll(failures);
        System.out.println();
        System.out.println("passed=" + passed + " failed=" + failures.size());
        if (!failures.isEmpty()) {
            failures.forEach(f -> System.out.println("  " + f));
            System.exit(1);
        }
    }

    static void check(boolean cond, String message) {
        if (!cond) {
            throw new AssertionError(message);
        }
    }

    static void equal(Object expected, Object actual, String what) {
        boolean same = expected instanceof Number && actual instanceof Number
                ? ((Number) expected).doubleValue() == ((Number) actual).doubleValue()
                : java.util.Objects.equals(expected, actual);
        if (!same) {
            throw new AssertionError(what + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }
}
