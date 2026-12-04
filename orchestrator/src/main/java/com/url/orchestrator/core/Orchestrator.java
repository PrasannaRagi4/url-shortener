package com.url.orchestrator.core;

import com.url.orchestrator.core.Model.Decision;
import com.url.orchestrator.core.Model.GateResult;
import com.url.orchestrator.core.Model.NonRetryableException;
import com.url.orchestrator.core.Model.PlanChange;
import com.url.orchestrator.core.Model.RunStatus;
import com.url.orchestrator.core.Model.StageStatus;
import com.url.orchestrator.governance.Approvals;
import com.url.orchestrator.governance.Policy;
import com.url.orchestrator.observability.AuditLog;
import com.url.orchestrator.observability.Hashing;
import com.url.orchestrator.observability.Json;
import com.url.orchestrator.observability.RunMetrics;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Stateful, graph-driven SDLC orchestrator.
 *
 * <p>Stages form an explicit dependency graph. Every stage whose dependencies are satisfied
 * runs, in parallel where the graph allows, and joins where it converges. Each stage passes
 * through: entry gates → pre-execution policies → (human approval) → bounded attempts with
 * exit gates → fallbacks → post-execution policies → (human sign-off or waiver). A failed
 * critical stage compensates completed work in reverse order. A policy block, a pending
 * approval, the {@code STOP} kill switch or the run deadline safe-stop the run without
 * undoing anything, and state is persisted after every transition so the run can resume.
 *
 * <p>On resume, and after every stage completes, each completed stage's input fingerprint
 * is recomputed. A stage whose inputs changed is invalidated together with its dependents;
 * a dependent whose inputs turn out unchanged once upstream re-runs is reused, not re-run.
 *
 * <p>One instance per run session.
 */
public final class Orchestrator {

    public static final String STOP_FILE = "STOP";
    public static final String STATE_FILE = "state.properties";

    public static final class Settings {
        public int parallelism = 3;
        public Duration maxRunDuration = Duration.ofMinutes(90);
        public Consumer<String> console = System.out::println;
    }

    public record StageRecord(String id, String phase, String risk, StageStatus status,
                              int attempts, long durationMs, String detail) {
    }

    public record RunResult(String runId, RunStatus status, String reason, List<StageRecord> stages,
                            Map<String, Object> metrics, Path runDir) {
        public StageStatus statusOf(String stageId) {
            return stages.stream().filter(s -> s.id().equals(stageId)).map(StageRecord::status).findFirst().orElse(null);
        }
    }

    private record Outcome(String stageId, StageStatus status, AgentOutput output, String detail, int attempts,
                           long durationMs, long recoveryMs, boolean awaitingApproval, String fingerprint,
                           String inputs) {
    }

    private static final class GateFailedException extends Exception {
        GateFailedException(String m) {
            super(m);
        }
    }

    private final Pipeline pipeline;
    private final List<Policy> policies;
    private final Approvals.Gateway approvals;
    private final Path workspace;
    private final Path runsRoot;
    private final Settings settings;

    private String runId;
    private Path runDir;
    private AuditLog audit;
    private final RunMetrics metrics = new RunMetrics();
    private final Blackboard board = new Blackboard();
    private final Map<String, Stage> stages = new LinkedHashMap<>();
    private final Map<String, Set<String>> deps = new LinkedHashMap<>();
    private final Map<String, StageStatus> status = new ConcurrentHashMap<>();
    private final Map<String, StageStatus> staleFrom = new HashMap<>();
    private final Map<String, String> fingerprints = new HashMap<>();
    private final Map<String, String> inputsAt = new HashMap<>();
    private final Map<String, String> details = new HashMap<>();
    private final Map<String, Integer> attemptsUsed = new HashMap<>();
    private final Map<String, Long> durations = new HashMap<>();
    private final List<String> completionOrder = new ArrayList<>();
    private final Map<String, List<String>> addedStages = new LinkedHashMap<>();
    private List<String> topo = List.of();
    private boolean used;

    public Orchestrator(Pipeline pipeline, List<Policy> policies, Approvals.Gateway approvals,
                        Path workspace, Path runsRoot, Settings settings) {
        this.pipeline = pipeline;
        this.policies = List.copyOf(policies);
        this.approvals = approvals;
        this.workspace = workspace.toAbsolutePath().normalize();
        this.runsRoot = runsRoot.toAbsolutePath().normalize();
        this.settings = settings;
    }

    // ------------------------------------------------------------------ entry points

    public RunResult start(String runId, Map<String, String> seeds) {
        begin(runId);
        if (Files.exists(runDir.resolve(STATE_FILE))) {
            throw new IllegalStateException("run '" + runId + "' already exists; resume it instead");
        }
        for (Stage s : pipeline.stages()) {
            addStage(s);
        }
        topo = topologicalOrder();
        stages.keySet().forEach(id -> status.put(id, StageStatus.PENDING));
        audit = AuditLog.open(runDir.resolve(AuditLog.FILE_NAME));
        audit.record(runId, "orchestrator", "RUN_STARTED", null, Map.of(
                "pipeline", pipeline.name(),
                "workspace", workspace.toString(),
                "graph", graphDescription(),
                "policies", policies.stream().map(p -> p.name() + "(" + p.category() + ")").toList()));
        seed(seeds);
        return execute();
    }

    public RunResult resume(String runId, Map<String, String> seeds) {
        begin(runId);
        if (!Files.exists(runDir.resolve(STATE_FILE))) {
            throw new IllegalStateException("run '" + runId + "' has no saved state to resume");
        }
        audit = AuditLog.open(runDir.resolve(AuditLog.FILE_NAME));
        AuditLog.Verification v = AuditLog.verify(audit.file());
        if (!v.intact()) {
            throw new IllegalStateException("refusing to resume: audit trail is not intact (" + v.detail() + ")");
        }
        loadState();
        topo = topologicalOrder();
        List<String> reset = new ArrayList<>();
        for (String id : stages.keySet()) {
            StageStatus st = status.get(id);
            if (st == null || st.isTerminalFailure() || st == StageStatus.RUNNING) {
                status.put(id, StageStatus.PENDING);
                reset.add(id);
            }
        }
        audit.record(runId, "orchestrator", "RUN_RESUMED", null, Map.of("reset", reset, "graph", graphDescription()));
        seed(seeds);
        invalidateChangedConsumers(null);
        return execute();
    }

    private void begin(String id) {
        if (used) {
            throw new IllegalStateException("an Orchestrator instance runs exactly one session");
        }
        used = true;
        if (id == null || !id.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("invalid run id: " + id);
        }
        this.runId = id;
        this.runDir = runsRoot.resolve(id);
        try {
            Files.createDirectories(runDir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void seed(Map<String, String> seeds) {
        for (Map.Entry<String, String> e : new java.util.TreeMap<>(seeds).entrySet()) {
            Blackboard.Entry before = board.get(e.getKey());
            Blackboard.Entry after = board.put(e.getKey(), e.getValue(), "human");
            if (before == null || before.version() != after.version()) {
                audit.record(runId, "human", "INPUT_PROVIDED", null, Map.of(
                        "key", e.getKey(), "version", after.version(), "sha256", after.sha256()));
            }
        }
    }

    // ------------------------------------------------------------------ scheduler

    private RunResult execute() {
        log("run " + runId + " - pipeline '" + pipeline.name() + "', " + stages.size() + " stages");
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, settings.parallelism), r -> {
            Thread t = new Thread(r, "stage-worker");
            t.setDaemon(true);
            return t;
        });
        ExecutorCompletionService<Outcome> completions = new ExecutorCompletionService<>(pool);
        Set<String> running = new HashSet<>();
        long deadline = System.currentTimeMillis() + settings.maxRunDuration.toMillis();
        String haltReason = null;
        RunStatus haltStatus = null;
        boolean rollbackNeeded = false;
        try {
            while (true) {
                if (haltReason == null) {
                    String stop = stopSignal(deadline);
                    if (stop != null) {
                        haltReason = stop;
                        haltStatus = RunStatus.SAFE_STOPPED;
                        audit.record(runId, "orchestrator", "SAFE_STOP", null, Map.of("reason", stop, "inFlight", new TreeSet<>(running)));
                        log("SAFE-STOP: " + stop + " (letting " + running.size() + " in-flight stage(s) finish)");
                    }
                }
                if (haltReason == null) {
                    skipBlockedDependents();
                    scheduleReady(completions, running);
                }
                if (running.isEmpty()) {
                    break;
                }
                Future<Outcome> done = completions.poll(250, TimeUnit.MILLISECONDS);
                if (done == null) {
                    continue;
                }
                Outcome o = done.get();
                running.remove(o.stageId());
                apply(o);
                if (o.status() == StageStatus.FAILED && stages.get(o.stageId()).critical()) {
                    rollbackNeeded = true;
                    if (haltStatus != RunStatus.ROLLED_BACK) {
                        haltReason = "critical stage '" + o.stageId() + "' failed: " + o.detail();
                        haltStatus = RunStatus.ROLLED_BACK;
                    }
                } else if (o.status() == StageStatus.BLOCKED && haltReason == null) {
                    haltReason = "stage '" + o.stageId() + "' " + o.detail();
                    haltStatus = o.awaitingApproval() ? RunStatus.AWAITING_APPROVAL : RunStatus.SAFE_STOPPED;
                }
                persistState(haltStatus == null ? "RUNNING" : haltStatus.name());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            haltReason = "orchestrator interrupted";
            haltStatus = RunStatus.SAFE_STOPPED;
        } catch (ExecutionException e) {
            // executeStage catches everything, so this is an engine defect. Fail closed.
            haltReason = "engine error: " + e.getCause();
            haltStatus = RunStatus.FAILED;
            rollbackNeeded = true;
        } finally {
            pool.shutdownNow();
        }

        if (rollbackNeeded && !rollbackCompleted(haltReason)) {
            haltStatus = RunStatus.FAILED;
            haltReason = haltReason + "; rollback incomplete - manual intervention required";
        }
        for (String id : stages.keySet()) {
            StageStatus st = status.get(id);
            if (st == StageStatus.PENDING || st == StageStatus.STALE) {
                status.put(id, haltReason != null ? StageStatus.STOPPED : StageStatus.SKIPPED);
                details.putIfAbsent(id, haltReason != null ? "not attempted: run halted" : "not reachable");
            }
        }
        RunStatus finalStatus = haltStatus;
        String reason = haltReason;
        if (finalStatus == null) {
            List<String> unsatisfied = stages.keySet().stream()
                    .filter(id -> !status.get(id).satisfiesDependency()).toList();
            finalStatus = unsatisfied.isEmpty() ? RunStatus.SUCCEEDED : RunStatus.FAILED;
            reason = unsatisfied.isEmpty() ? "all stages satisfied" : "non-critical stage(s) did not complete: " + unsatisfied;
        }
        return finish(finalStatus, reason);
    }

    private String stopSignal(long deadline) {
        if (Files.exists(runDir.resolve(STOP_FILE))) {
            return "kill switch: " + runDir.resolve(STOP_FILE) + " present";
        }
        if (System.currentTimeMillis() > deadline) {
            return "run deadline of " + settings.maxRunDuration + " exceeded";
        }
        return null;
    }

    private void skipBlockedDependents() {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String id : topo) {
                StageStatus st = status.get(id);
                if (st != StageStatus.PENDING && st != StageStatus.STALE) {
                    continue;
                }
                for (String d : deps.get(id)) {
                    if (status.get(d).isTerminalFailure()) {
                        status.put(id, StageStatus.SKIPPED);
                        details.put(id, "dependency '" + d + "' is " + status.get(d));
                        audit.record(runId, "orchestrator", "STAGE_SKIPPED", id, Map.of("dependency", d, "dependencyStatus", status.get(d).name()));
                        log("  skip " + id + " (dependency " + d + " " + status.get(d) + ")");
                        changed = true;
                        break;
                    }
                }
            }
        }
    }

    private void scheduleReady(ExecutorCompletionService<Outcome> completions, Set<String> running) {
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String id : topo) {
                StageStatus st = status.get(id);
                if ((st != StageStatus.PENDING && st != StageStatus.STALE) || running.contains(id)) {
                    continue;
                }
                if (!deps.get(id).stream().allMatch(d -> status.get(d).satisfiesDependency())) {
                    continue;
                }
                Stage stage = stages.get(id);
                String fp = fingerprint(stage);
                if (st == StageStatus.STALE && fp.equals(fingerprints.get(id))) {
                    StageStatus previous = staleFrom.getOrDefault(id, StageStatus.SUCCEEDED);
                    status.put(id, previous);
                    staleFrom.remove(id);
                    metrics.stageReused();
                    audit.record(runId, "orchestrator", "STAGE_REUSED", id, Map.of(
                            "reason", "inputs unchanged after upstream re-ran", "inputs", inputs(stage)));
                    log("  reuse " + id + " (inputs unchanged)");
                    changed = true;
                    continue;
                }
                status.put(id, StageStatus.RUNNING);
                running.add(id);
                String in = inputs(stage);
                completions.submit(() -> executeStage(stage, fp, in));
                changed = true;
            }
        }
    }

    // ------------------------------------------------------------------ one stage

    private Outcome executeStage(Stage s, String fingerprint, String inputs) {
        long t0 = System.currentTimeMillis();
        StageContext ctx = new StageContext(runId, s, board, workspace, runDir, 1, status);
        log("> " + s.id() + " [" + s.phase() + ", risk " + s.risk() + "]");
        audit.record(runId, "orchestrator", "STAGE_STARTED", s.id(), Map.of(
                "phase", s.phase().name(), "risk", s.risk().name(), "agent", s.agent().name(),
                "maxAttempts", s.maxAttempts(), "inputs", inputs, "fingerprint", fingerprint));
        try {
            for (Gate g : s.entryGates()) {
                GateResult r = g.evaluate(ctx, null);
                audit.record(runId, "orchestrator", "GATE_EVALUATED", s.id(), Map.of(
                        "gate", g.name(), "kind", "entry", "passed", r.passed(), "detail", r.detail()));
                if (!r.passed()) {
                    return failed(s, "entry gate '" + g.name() + "' failed: " + r.detail(), 0, t0);
                }
            }

            List<String> reasons = new ArrayList<>();
            for (Policy p : policies) {
                Policy.Result r = p.evaluate(Policy.Checkpoint.PRE_EXECUTION, s, ctx, null);
                auditPolicy(s, p, Policy.Checkpoint.PRE_EXECUTION, r);
                if (r.verdict() == Policy.Verdict.BLOCK) {
                    metrics.policyBlock();
                    return blocked(s, "blocked by policy '" + p.name() + "': " + r.reason(), false, 0, t0);
                }
                if (r.verdict() == Policy.Verdict.REQUIRE_APPROVAL) {
                    reasons.add(p.name() + ": " + r.reason());
                }
            }
            if (s.preApproval()) {
                reasons.add("stage declares a pre-execution human checkpoint");
            }
            if (!reasons.isEmpty()) {
                Outcome gate = approvalCheckpoint(s, Approvals.Kind.PRE_EXECUTION, reasons, s.description(), 0, t0, null);
                if (gate != null) {
                    return gate;
                }
            }

            AgentOutput out = null;
            String lastError = null;
            long firstFailure = -1;
            int made = 0;
            for (int attempt = 1; attempt <= s.maxAttempts(); attempt++) {
                made = attempt;
                metrics.attempt();
                try {
                    out = invoke(s, s.agent(), ctx.withAttempt(attempt));
                    break;
                } catch (Exception e) {
                    boolean retryable = !(e instanceof NonRetryableException);
                    lastError = describe(e);
                    firstFailure = firstFailure < 0 ? System.currentTimeMillis() : firstFailure;
                    audit.record(runId, s.agent().name(), "ATTEMPT_FAILED", s.id(), Map.of(
                            "attempt", attempt, "error", lastError, "retryable", retryable));
                    log("  x " + s.id() + " attempt " + attempt + "/" + s.maxAttempts() + ": " + lastError);
                    if (!retryable) {
                        break;
                    }
                    if (attempt < s.maxAttempts()) {
                        long backoff = s.backoffMillis() * (1L << (attempt - 1));
                        metrics.retry();
                        audit.record(runId, "orchestrator", "RETRY_SCHEDULED", s.id(), Map.of("nextAttempt", attempt + 1, "backoffMs", backoff));
                        Thread.sleep(backoff);
                    }
                }
            }

            boolean degraded = false;
            if (out == null) {
                for (Agent fb : s.fallbacks()) {
                    metrics.fallback();
                    audit.record(runId, "orchestrator", "FALLBACK_STARTED", s.id(), Map.of("agent", fb.name(), "primaryError", lastError));
                    log("  -> " + s.id() + " falling back to " + fb.name());
                    try {
                        out = invoke(s, fb, ctx.withAttempt(made + 1));
                        degraded = true;
                        audit.record(runId, fb.name(), "FALLBACK_SUCCEEDED", s.id(), Map.of("summary", out.summary()));
                        break;
                    } catch (Exception e) {
                        lastError = lastError + " | fallback " + fb.name() + ": " + describe(e);
                        audit.record(runId, fb.name(), "FALLBACK_FAILED", s.id(), Map.of("error", describe(e)));
                        log("  x fallback " + fb.name() + ": " + describe(e));
                    }
                }
            }
            if (out == null) {
                return failed(s, lastError, made, t0);
            }
            degraded = degraded || out.isDegraded();

            List<String> post = new ArrayList<>();
            for (Policy p : policies) {
                Policy.Result r = p.evaluate(Policy.Checkpoint.POST_EXECUTION, s, ctx, out);
                auditPolicy(s, p, Policy.Checkpoint.POST_EXECUTION, r);
                if (r.verdict() == Policy.Verdict.BLOCK) {
                    metrics.policyBlock();
                    compensate(s, ctx, "post-execution policy block");
                    return failed(s, "output rejected by policy '" + p.name() + "': " + r.reason(), made, t0);
                }
                if (r.verdict() == Policy.Verdict.REQUIRE_APPROVAL) {
                    post.add(p.name() + ": " + r.reason());
                }
            }
            if (degraded) {
                Outcome w = approvalCheckpoint(s, Approvals.Kind.WAIVER,
                        List.of("result is a degraded fallback; primary failed: " + lastError),
                        out.summary(), made, t0, ctx);
                if (w != null) {
                    return w;
                }
            }
            if (out.escalation() != null) {
                post.add("agent escalated: " + out.escalation());
            }
            if (s.signoff()) {
                post.add("stage declares an output sign-off checkpoint");
            }
            if (!post.isEmpty()) {
                Outcome so = approvalCheckpoint(s, Approvals.Kind.SIGNOFF, post, out.summary(), made, t0, ctx);
                if (so != null) {
                    return so;
                }
            }
            long recovery = firstFailure > 0 ? System.currentTimeMillis() - firstFailure : -1;
            return new Outcome(s.id(), degraded ? StageStatus.WAIVED : StageStatus.SUCCEEDED, out, out.summary(),
                    made, System.currentTimeMillis() - t0, recovery, false, fingerprint, inputs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return blocked(s, "interrupted", false, 0, t0);
        } catch (RuntimeException e) {
            return failed(s, "engine error in stage: " + describe(e), 0, t0);
        }
    }

    private AgentOutput invoke(Stage s, Agent agent, StageContext ctx) throws Exception {
        AgentOutput out;
        try {
            out = agent.run(ctx);
        } catch (IllegalStateException e) {
            if (String.valueOf(e.getMessage()).startsWith("Autonomy boundary")) {
                throw new NonRetryableException(e.getMessage());
            }
            throw e;
        }
        if (out == null) {
            throw new IllegalStateException("agent " + agent.name() + " returned no output");
        }
        for (String key : out.values().keySet()) {
            if (!key.startsWith(s.id() + ".")) {
                throw new NonRetryableException("Autonomy boundary: " + agent.name()
                        + " wrote '" + key + "' outside namespace '" + s.id() + ".'");
            }
        }
        for (Gate g : s.exitGates()) {
            GateResult r = g.evaluate(ctx, out);
            audit.record(runId, "orchestrator", "GATE_EVALUATED", s.id(), Map.of(
                    "gate", g.name(), "kind", "exit", "passed", r.passed(), "detail", r.detail(), "attempt", ctx.attempt()));
            if (!r.passed()) {
                throw new GateFailedException("exit gate '" + g.name() + "' failed: " + r.detail());
            }
        }
        return out;
    }

    /** @return null when approved, otherwise the outcome that ends the stage */
    private Outcome approvalCheckpoint(Stage s, Approvals.Kind kind, List<String> reasons, String summary,
                                       int attempts, long t0, StageContext ctxForCompensation) {
        metrics.approvalRequested();
        Approvals.Request req = new Approvals.Request(runId, s.id(), kind, s.risk(), reasons, summary);
        audit.record(runId, "orchestrator", "APPROVAL_REQUESTED", s.id(), Map.of(
                "kind", kind.name(), "key", req.key(), "reasons", reasons));
        Approvals.Decision d = approvals.request(req);
        switch (d.outcome()) {
            case APPROVED -> {
                metrics.approvalGranted();
                audit.record(runId, "human:" + d.approver(), "APPROVAL_GRANTED", s.id(), Map.of("key", req.key(), "comment", d.comment()));
                log("  ok " + kind + " approved for " + s.id() + " by " + d.approver());
                return null;
            }
            case REJECTED -> {
                metrics.approvalRejected();
                audit.record(runId, "human:" + d.approver(), "APPROVAL_REJECTED", s.id(), Map.of("key", req.key(), "comment", d.comment()));
                if (ctxForCompensation != null) {
                    compensate(s, ctxForCompensation, kind + " rejected");
                }
                return failed(s, kind + " rejected by " + d.approver() + (d.comment().isBlank() ? "" : ": " + d.comment()), attempts, t0);
            }
            default -> {
                metrics.approvalPending();
                audit.record(runId, "orchestrator", "APPROVAL_PENDING", s.id(), Map.of("key", req.key()));
                return blocked(s, "awaiting " + kind + " approval - record '" + req.key() + "=approve' and resume",
                        true, attempts, t0);
            }
        }
    }

    private Outcome failed(Stage s, String detail, int attempts, long t0) {
        return new Outcome(s.id(), StageStatus.FAILED, null, detail, attempts, System.currentTimeMillis() - t0, -1, false, null, null);
    }

    private Outcome blocked(Stage s, String detail, boolean awaiting, int attempts, long t0) {
        return new Outcome(s.id(), StageStatus.BLOCKED, null, detail, attempts, System.currentTimeMillis() - t0, -1, awaiting, null, null);
    }

    private void auditPolicy(Stage s, Policy p, Policy.Checkpoint cp, Policy.Result r) {
        audit.record(runId, "policy:" + p.name(), "POLICY_EVALUATED", s.id(), Map.of(
                "category", p.category().name(), "checkpoint", cp.name(), "verdict", r.verdict().name(), "reason", r.reason()));
    }

    // ------------------------------------------------------------------ applying results

    private void apply(Outcome o) {
        String id = o.stageId();
        status.put(id, o.status());
        details.put(id, o.detail());
        attemptsUsed.put(id, o.attempts());
        durations.put(id, o.durationMs());
        switch (o.status()) {
            case SUCCEEDED, WAIVED -> {
                AgentOutput out = o.output();
                Map<String, Object> written = new LinkedHashMap<>();
                for (Map.Entry<String, String> e : out.values().entrySet()) {
                    Blackboard.Entry entry = board.put(e.getKey(), e.getValue(), id);
                    written.put(e.getKey(), "v" + entry.version());
                }
                fingerprints.put(id, o.fingerprint());
                inputsAt.put(id, o.inputs());
                staleFrom.remove(id);
                completionOrder.remove(id);
                completionOrder.add(id);
                metrics.stageSucceeded(id, o.durationMs());
                if (o.recoveryMs() >= 0) {
                    metrics.recovered(o.recoveryMs());
                }
                audit.record(runId, stages.get(id).agent().name(), "STAGE_" + o.status().name(), id, Map.of(
                        "summary", out.summary(), "attempts", o.attempts(), "durationMs", o.durationMs(),
                        "outputs", written, "artifacts", out.artifacts().stream().map(this::relative).toList()));
                recordDecisions(id, out.decisions());
                log("  ok " + id + " " + o.status() + " - " + out.summary());
                applyPlanChanges(id, out.planChanges());
                invalidateChangedConsumers(id);
            }
            case FAILED -> {
                metrics.stageFailed(id, o.durationMs());
                audit.record(runId, "orchestrator", "STAGE_FAILED", id, Map.of("detail", o.detail(), "attempts", o.attempts()));
                log("  x " + id + " FAILED - " + o.detail());
            }
            default -> {
                audit.record(runId, "orchestrator", "STAGE_" + o.status().name(), id, Map.of("detail", o.detail()));
                log("  # " + id + " " + o.status() + " - " + o.detail());
            }
        }
    }

    private void recordDecisions(String stageId, List<Decision> decisions) {
        if (decisions.isEmpty()) {
            return;
        }
        StringBuilder md = new StringBuilder();
        for (Decision d : decisions) {
            List<String> lineage = d.basedOn().stream().map(k -> {
                Blackboard.Entry e = board.get(k);
                return e == null ? k + "@absent" : k + "@v" + e.version() + " (from " + e.producer() + ")";
            }).toList();
            audit.record(runId, stages.get(stageId).agent().name(), "DECISION_RECORDED", stageId, Map.of(
                    "decision", d.statement(), "rationale", d.rationale(), "basedOn", lineage));
            md.append("- **[").append(stageId).append("]** ").append(d.statement()).append("  \n")
                    .append("  _why:_ ").append(d.rationale()).append("  \n")
                    .append("  _based on:_ ").append(lineage.isEmpty() ? "-" : String.join(", ", lineage)).append('\n');
        }
        appendFile(runDir.resolve("lineage.md"), md.toString());
    }

    private void applyPlanChanges(String requestedBy, List<PlanChange> changes) {
        for (PlanChange pc : changes) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("requestedBy", requestedBy);
            d.put("stage", pc.stageId());
            d.put("blocks", pc.blocks());
            d.put("reason", pc.reason());
            if (stages.containsKey(pc.stageId())) {
                audit.record(runId, "orchestrator", "PLAN_CHANGE_IGNORED", requestedBy, withNote(d, "stage already in plan"));
                continue;
            }
            Stage added = pipeline.dynamicStage(pc.stageId());
            if (added == null) {
                audit.record(runId, "orchestrator", "PLAN_CHANGE_REJECTED", requestedBy, withNote(d, "not a permitted dynamic stage"));
                log("  ! plan change rejected: unknown stage " + pc.stageId());
                continue;
            }
            List<String> notPending = pc.blocks().stream()
                    .filter(b -> !stages.containsKey(b) || (status.get(b) != StageStatus.PENDING && status.get(b) != StageStatus.STALE))
                    .toList();
            if (!notPending.isEmpty()) {
                audit.record(runId, "orchestrator", "PLAN_CHANGE_REJECTED", requestedBy, withNote(d, "cannot gate stages already started: " + notPending));
                continue;
            }
            addStage(added);
            pc.blocks().forEach(b -> deps.get(b).add(added.id()));
            try {
                topo = topologicalOrder();
            } catch (IllegalStateException cycle) {
                pc.blocks().forEach(b -> deps.get(b).remove(added.id()));
                stages.remove(added.id());
                deps.remove(added.id());
                topo = topologicalOrder();
                audit.record(runId, "orchestrator", "PLAN_CHANGE_REJECTED", requestedBy, withNote(d, cycle.getMessage()));
                continue;
            }
            status.put(added.id(), StageStatus.PENDING);
            addedStages.put(added.id(), pc.blocks());
            metrics.replan();
            audit.record(runId, "orchestrator", "PLAN_CHANGED", requestedBy, d);
            log("  ~ re-plan: inserted '" + added.id() + "' before " + pc.blocks() + " - " + pc.reason());
        }
    }

    /**
     * Any completed stage whose inputs no longer match what it ran against is invalidated,
     * along with everything downstream of it.
     */
    private void invalidateChangedConsumers(String changedBy) {
        for (String id : topo) {
            StageStatus st = status.get(id);
            if (id.equals(changedBy) || st == null || !st.satisfiesDependency() || fingerprints.get(id) == null) {
                continue;
            }
            Stage s = stages.get(id);
            if (!fingerprint(s).equals(fingerprints.get(id))) {
                markStale(id, "inputs changed: was [" + inputsAt.getOrDefault(id, "?") + "], now [" + inputs(s) + "]");
            }
        }
    }

    private void markStale(String root, String reason) {
        Deque<String> queue = new ArrayDeque<>();
        queue.add(root);
        Set<String> seen = new HashSet<>();
        while (!queue.isEmpty()) {
            String id = queue.poll();
            if (!seen.add(id)) {
                continue;
            }
            StageStatus st = status.get(id);
            if (st != null && st.satisfiesDependency()) {
                staleFrom.put(id, st);
                status.put(id, StageStatus.STALE);
                metrics.replan();
                String why = id.equals(root) ? reason : "upstream '" + root + "' invalidated";
                audit.record(runId, "orchestrator", "STAGE_INVALIDATED", id, Map.of("reason", why));
                log("  ~ re-plan: " + id + " invalidated - " + why);
            }
            for (Map.Entry<String, Set<String>> e : deps.entrySet()) {
                if (e.getValue().contains(id)) {
                    queue.add(e.getKey());
                }
            }
        }
    }

    // ------------------------------------------------------------------ rollback

    private boolean rollbackCompleted(String reason) {
        audit.record(runId, "orchestrator", "ROLLBACK_STARTED", null, Map.of("reason", String.valueOf(reason)));
        log("ROLLBACK: compensating completed stages in reverse order");
        List<String> order = new ArrayList<>(completionOrder);
        Collections.reverse(order);
        boolean ok = true;
        for (String id : order) {
            Stage s = stages.get(id);
            if (!status.get(id).satisfiesDependency() || s.rollback() == null) {
                continue;
            }
            ok &= compensate(s, new StageContext(runId, s, board, workspace, runDir, 0, status), "run rollback");
        }
        audit.record(runId, "orchestrator", "ROLLBACK_FINISHED", null, Map.of("complete", ok));
        return ok;
    }

    private boolean compensate(Stage s, StageContext ctx, String why) {
        if (s.rollback() == null) {
            return true;
        }
        try {
            s.rollback().rollback(ctx);
            metrics.rollback();
            status.put(s.id(), StageStatus.ROLLED_BACK);
            audit.record(runId, "orchestrator", "STAGE_ROLLED_BACK", s.id(), Map.of("reason", why));
            log("  <- rolled back " + s.id() + " (" + why + ")");
            return true;
        } catch (Exception e) {
            audit.record(runId, "orchestrator", "ROLLBACK_FAILED", s.id(), Map.of("reason", why, "error", describe(e)));
            log("  !! rollback of " + s.id() + " FAILED: " + describe(e));
            return false;
        }
    }

    // ------------------------------------------------------------------ graph

    private void addStage(Stage s) {
        if (stages.containsKey(s.id())) {
            throw new IllegalArgumentException("duplicate stage id " + s.id());
        }
        stages.put(s.id(), s);
        deps.put(s.id(), new LinkedHashSet<>(s.dependsOn()));
    }

    private List<String> topologicalOrder() {
        for (Map.Entry<String, Set<String>> e : deps.entrySet()) {
            for (String d : e.getValue()) {
                if (!stages.containsKey(d)) {
                    throw new IllegalArgumentException("stage '" + e.getKey() + "' depends on unknown stage '" + d + "'");
                }
            }
        }
        Map<String, Integer> indegree = new LinkedHashMap<>();
        stages.keySet().forEach(id -> indegree.put(id, deps.get(id).size()));
        List<String> order = new ArrayList<>();
        Deque<String> ready = new ArrayDeque<>();
        indegree.forEach((id, n) -> {
            if (n == 0) {
                ready.add(id);
            }
        });
        while (!ready.isEmpty()) {
            String id = ready.poll();
            order.add(id);
            for (String other : stages.keySet()) {
                if (deps.get(other).contains(id) && indegree.merge(other, -1, Integer::sum) == 0) {
                    ready.add(other);
                }
            }
        }
        if (order.size() != stages.size()) {
            Set<String> cyclic = new TreeSet<>(stages.keySet());
            cyclic.removeAll(order);
            throw new IllegalStateException("dependency cycle among " + cyclic);
        }
        return order;
    }

    private String graphDescription() {
        return deps.entrySet().stream()
                .map(e -> e.getKey() + "<-" + (e.getValue().isEmpty() ? "none" : String.join("+", e.getValue())))
                .collect(Collectors.joining(" "));
    }

    private String inputs(Stage s) {
        return s.reads().stream().sorted().map(k -> {
            Blackboard.Entry e = board.get(k);
            return k + "@" + (e == null ? "absent" : "v" + e.version());
        }).collect(Collectors.joining(", "));
    }

    private String fingerprint(Stage s) {
        String material = s.reads().stream().sorted().map(k -> {
            Blackboard.Entry e = board.get(k);
            return k + "=" + (e == null ? "absent" : e.sha256());
        }).collect(Collectors.joining("\n"));
        return Hashing.sha256(s.id() + "\n" + material);
    }

    // ------------------------------------------------------------------ persistence

    private void persistState(String runStatus) {
        Properties p = new Properties();
        p.setProperty("run.id", runId);
        p.setProperty("run.pipeline", pipeline.name());
        p.setProperty("run.status", runStatus);
        p.setProperty("run.updatedAt", Instant.now().toString());
        p.setProperty("plan.added", addedStages.entrySet().stream()
                .map(e -> e.getKey() + ":" + String.join("|", e.getValue())).collect(Collectors.joining(",")));
        p.setProperty("completion.order", String.join(",", completionOrder));
        for (String id : stages.keySet()) {
            p.setProperty("stage." + id + ".status", status.get(id).name());
            putIfPresent(p, "stage." + id + ".fingerprint", fingerprints.get(id));
            putIfPresent(p, "stage." + id + ".inputs", inputsAt.get(id));
            putIfPresent(p, "stage." + id + ".detail", details.get(id));
            if (attemptsUsed.containsKey(id)) {
                p.setProperty("stage." + id + ".attempts", Integer.toString(attemptsUsed.get(id)));
                p.setProperty("stage." + id + ".durationMs", Long.toString(durations.getOrDefault(id, 0L)));
            }
            if (staleFrom.containsKey(id)) {
                p.setProperty("stage." + id + ".staleFrom", staleFrom.get(id).name());
            }
        }
        int i = 0;
        for (Blackboard.Entry e : board.snapshot().values()) {
            String k = "board." + (i++) + ".";
            p.setProperty(k + "key", e.key());
            p.setProperty(k + "value", Base64.getEncoder().encodeToString(e.value().getBytes(StandardCharsets.UTF_8)));
            p.setProperty(k + "producer", e.producer());
            p.setProperty(k + "version", Integer.toString(e.version()));
            p.setProperty(k + "sha256", e.sha256());
        }
        Path tmp = runDir.resolve(STATE_FILE + ".tmp");
        try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
            p.store(w, "orchestrator run state - do not edit; delete the run directory to start over");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            Files.move(tmp, runDir.resolve(STATE_FILE), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void putIfPresent(Properties p, String k, String v) {
        if (v != null) {
            p.setProperty(k, v);
        }
    }

    private void loadState() {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(runDir.resolve(STATE_FILE), StandardCharsets.UTF_8)) {
            p.load(r);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (!pipeline.name().equals(p.getProperty("run.pipeline"))) {
            throw new IllegalStateException("run '" + runId + "' belongs to pipeline '" + p.getProperty("run.pipeline") + "'");
        }
        for (Stage s : pipeline.stages()) {
            addStage(s);
        }
        String added = p.getProperty("plan.added", "");
        if (!added.isBlank()) {
            for (String item : added.split(",")) {
                String[] parts = item.split(":", 2);
                Stage s = pipeline.dynamicStage(parts[0]);
                if (s == null) {
                    throw new IllegalStateException("saved plan references unknown dynamic stage " + parts[0]);
                }
                addStage(s);
                List<String> blocks = parts.length > 1 && !parts[1].isBlank() ? List.of(parts[1].split("\\|")) : List.of();
                blocks.forEach(b -> deps.get(b).add(s.id()));
                addedStages.put(s.id(), blocks);
            }
        }
        for (String id : stages.keySet()) {
            String st = p.getProperty("stage." + id + ".status");
            status.put(id, st == null ? StageStatus.PENDING : StageStatus.valueOf(st));
            String fp = p.getProperty("stage." + id + ".fingerprint");
            if (fp != null) {
                fingerprints.put(id, fp);
            }
            String in = p.getProperty("stage." + id + ".inputs");
            if (in != null) {
                inputsAt.put(id, in);
            }
            String detail = p.getProperty("stage." + id + ".detail");
            if (detail != null) {
                details.put(id, detail);
            }
            String attempts = p.getProperty("stage." + id + ".attempts");
            if (attempts != null) {
                attemptsUsed.put(id, Integer.parseInt(attempts));
                durations.put(id, Long.parseLong(p.getProperty("stage." + id + ".durationMs", "0")));
            }
            String sf = p.getProperty("stage." + id + ".staleFrom");
            if (sf != null) {
                staleFrom.put(id, StageStatus.valueOf(sf));
            }
        }
        String order = p.getProperty("completion.order", "");
        if (!order.isBlank()) {
            completionOrder.addAll(List.of(order.split(",")));
        }
        for (int i = 0; p.getProperty("board." + i + ".key") != null; i++) {
            String k = "board." + i + ".";
            board.restore(new Blackboard.Entry(
                    p.getProperty(k + "key"),
                    new String(Base64.getDecoder().decode(p.getProperty(k + "value")), StandardCharsets.UTF_8),
                    p.getProperty(k + "producer"),
                    Integer.parseInt(p.getProperty(k + "version")),
                    p.getProperty(k + "sha256")));
        }
    }

    // ------------------------------------------------------------------ reporting

    private RunResult finish(RunStatus finalStatus, String reason) {
        metrics.finish();
        Map<String, Object> snapshot = metrics.snapshot(runId, pipeline.name(), finalStatus.name());
        List<StageRecord> records = new ArrayList<>();
        for (String id : topo) {
            Stage s = stages.get(id);
            records.add(new StageRecord(id, s.phase().name(), s.risk().name(), status.get(id),
                    attemptsUsed.getOrDefault(id, 0), durations.getOrDefault(id, 0L), details.getOrDefault(id, "")));
        }
        audit.record(runId, "orchestrator", "RUN_FINISHED", null, Map.of(
                "status", finalStatus.name(), "reason", String.valueOf(reason),
                "retries", metrics.retries(), "rollbacks", metrics.rollbacks(), "replans", metrics.replans()));
        persistState(finalStatus.name());
        writeFile(runDir.resolve("metrics.json"), Json.write(snapshot));
        RunMetrics.appendHistory(runsRoot, snapshot);
        AuditLog.Verification v = AuditLog.verify(audit.file());
        writeFile(runDir.resolve("report.md"), report(finalStatus, reason, records, snapshot, v));
        log("run " + runId + " -> " + finalStatus + " (" + reason + ")");
        log("report: " + runDir.resolve("report.md"));
        return new RunResult(runId, finalStatus, reason, records, snapshot, runDir);
    }

    private String report(RunStatus st, String reason, List<StageRecord> records, Map<String, Object> m,
                          AuditLog.Verification v) {
        StringBuilder r = new StringBuilder();
        r.append("# Orchestration report - `").append(runId).append("`\n\n");
        r.append("| | |\n|---|---|\n");
        r.append("| Pipeline | ").append(pipeline.name()).append(" |\n");
        r.append("| Outcome | **").append(st).append("** |\n");
        r.append("| Reason | ").append(escape(reason)).append(" |\n");
        r.append("| Session latency | ").append(m.get("latencyMs")).append(" ms |\n");
        r.append("| Audit trail | ").append(v.records()).append(" records, ").append(v.intact() ? "chain intact" : "**BROKEN: " + v.detail() + "**")
                .append(", head `").append(v.headHash(), 0, Math.min(16, v.headHash().length())).append("...` |\n\n");
        r.append("## Stages\n\n| Stage | Phase | Risk | Status | Attempts | ms | Detail |\n|---|---|---|---|---|---|---|\n");
        for (StageRecord s : records) {
            r.append("| ").append(s.id()).append(" | ").append(s.phase()).append(" | ").append(s.risk()).append(" | **")
                    .append(s.status()).append("** | ").append(s.attempts()).append(" | ").append(s.durationMs())
                    .append(" | ").append(escape(s.detail())).append(" |\n");
        }
        r.append("\n## Dependency graph\n\n```mermaid\ngraph LR\n");
        for (String id : topo) {
            r.append("  ").append(id.replace('-', '_')).append("[\"").append(id).append("<br/>").append(status.get(id)).append("\"]\n");
            for (String d : deps.get(id)) {
                r.append("  ").append(d.replace('-', '_')).append(" --> ").append(id.replace('-', '_')).append('\n');
            }
        }
        r.append("```\n\n");
        if (!addedStages.isEmpty()) {
            r.append("Stages inserted by re-planning: ").append(addedStages.keySet()).append("\n\n");
        }
        r.append("## Reliability metrics (this session)\n\n```json\n").append(Json.write(m)).append("\n```\n\n");
        r.append("## Traceability\n\n- Decision lineage: `lineage.md`\n- Audit trail: `audit.jsonl` (verify with `orchestrate verify-audit ")
                .append(runId).append("`)\n- Stage logs and artifacts: `stages/<stage>/`\n");
        return r.toString();
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("|", "\\|").replace("\n", " ");
    }

    private Map<String, Object> withNote(Map<String, Object> d, String note) {
        Map<String, Object> copy = new LinkedHashMap<>(d);
        copy.put("note", note);
        return copy;
    }

    private String relative(Path p) {
        return p.startsWith(workspace) ? workspace.relativize(p).toString().replace('\\', '/') : p.toString();
    }

    private static String describe(Throwable e) {
        String m = e.getMessage();
        return e.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }

    private void log(String line) {
        settings.console.accept(line);
    }

    private static void writeFile(Path p, String content) {
        try {
            Files.writeString(p, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void appendFile(Path p, String content) {
        try {
            Files.writeString(p, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
