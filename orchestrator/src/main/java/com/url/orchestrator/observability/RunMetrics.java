package com.url.orchestrator.observability;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Reliability metrics for one orchestration session, plus aggregation across the run
 * history. MTTR is measured at two levels: stage recovery (first failed attempt → eventual
 * success via retry or fallback, within a run) and pipeline recovery (a failed run → the next
 * successful run of the same pipeline).
 */
public final class RunMetrics {

    public static final String HISTORY_FILE = "metrics-history.jsonl";

    private final long startedAt = System.currentTimeMillis();
    private volatile long endedAt;
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicInteger retries = new AtomicInteger();
    private final AtomicInteger fallbacks = new AtomicInteger();
    private final AtomicInteger rollbacks = new AtomicInteger();
    private final AtomicInteger policyBlocks = new AtomicInteger();
    private final AtomicInteger replans = new AtomicInteger();
    private final AtomicInteger approvalsRequested = new AtomicInteger();
    private final AtomicInteger approvalsGranted = new AtomicInteger();
    private final AtomicInteger approvalsRejected = new AtomicInteger();
    private final AtomicInteger approvalsPending = new AtomicInteger();
    private final AtomicInteger stagesSucceeded = new AtomicInteger();
    private final AtomicInteger stagesFailed = new AtomicInteger();
    private final AtomicInteger stagesReused = new AtomicInteger();
    private final Map<String, Long> stageDurations = new ConcurrentHashMap<>();
    private final List<Long> recoveryMillis = new ArrayList<>();

    public void attempt() { attempts.incrementAndGet(); }
    public void retry() { retries.incrementAndGet(); }
    public void fallback() { fallbacks.incrementAndGet(); }
    public void rollback() { rollbacks.incrementAndGet(); }
    public void policyBlock() { policyBlocks.incrementAndGet(); }
    public void replan() { replans.incrementAndGet(); }
    public void approvalRequested() { approvalsRequested.incrementAndGet(); }
    public void approvalGranted() { approvalsGranted.incrementAndGet(); }
    public void approvalRejected() { approvalsRejected.incrementAndGet(); }
    public void approvalPending() { approvalsPending.incrementAndGet(); }
    public void stageSucceeded(String id, long ms) { stagesSucceeded.incrementAndGet(); stageDurations.put(id, ms); }
    public void stageFailed(String id, long ms) { stagesFailed.incrementAndGet(); stageDurations.put(id, ms); }
    public void stageReused() { stagesReused.incrementAndGet(); }

    public synchronized void recovered(long ms) {
        recoveryMillis.add(ms);
    }

    public void finish() {
        endedAt = System.currentTimeMillis();
    }

    public int retries() { return retries.get(); }
    public int rollbacks() { return rollbacks.get(); }
    public int fallbacks() { return fallbacks.get(); }
    public int replans() { return replans.get(); }
    public int policyBlocks() { return policyBlocks.get(); }

    public synchronized Map<String, Object> snapshot(String runId, String pipeline, String outcome) {
        long end = endedAt == 0 ? System.currentTimeMillis() : endedAt;
        int executed = stagesSucceeded.get() + stagesFailed.get();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("runId", runId);
        m.put("pipeline", pipeline);
        m.put("outcome", outcome);
        m.put("startedAt", startedAt);
        m.put("endedAt", end);
        m.put("latencyMs", end - startedAt);
        m.put("stagesExecuted", executed);
        m.put("stagesSucceeded", stagesSucceeded.get());
        m.put("stagesFailed", stagesFailed.get());
        m.put("stagesReused", stagesReused.get());
        m.put("stageSuccessRate", executed == 0 ? 1.0 : round((double) stagesSucceeded.get() / executed));
        m.put("attempts", attempts.get());
        m.put("retries", retries.get());
        m.put("fallbacks", fallbacks.get());
        m.put("rollbacks", rollbacks.get());
        m.put("policyBlocks", policyBlocks.get());
        m.put("replans", replans.get());
        m.put("approvalsRequested", approvalsRequested.get());
        m.put("approvalsGranted", approvalsGranted.get());
        m.put("approvalsRejected", approvalsRejected.get());
        m.put("approvalsPending", approvalsPending.get());
        m.put("recoveries", recoveryMillis.size());
        m.put("stageMttrMs", recoveryMillis.isEmpty() ? 0 : recoveryMillis.stream().mapToLong(Long::longValue).sum() / recoveryMillis.size());
        m.put("stageDurationsMs", new LinkedHashMap<>(stageDurations));
        return m;
    }

    public static void appendHistory(Path runsRoot, Map<String, Object> snapshot) {
        Map<String, Object> flat = new LinkedHashMap<>(snapshot);
        flat.remove("stageDurationsMs");
        try {
            Files.createDirectories(runsRoot);
            Files.writeString(runsRoot.resolve(HISTORY_FILE), Json.write(flat) + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Aggregates every recorded session: success rate, retry/rollback frequency, MTTR, latency. */
    public static Map<String, Object> aggregate(Path runsRoot) {
        Path f = runsRoot.resolve(HISTORY_FILE);
        Map<String, Object> out = new LinkedHashMap<>();
        if (!Files.exists(f)) {
            out.put("sessions", 0);
            return out;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(f, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        lines.removeIf(String::isBlank);
        int n = lines.size();
        int succeeded = 0;
        long retries = 0;
        long rollbacks = 0;
        long fallbacks = 0;
        long recoveries = 0;
        double stageMttrWeighted = 0;
        List<Long> latencies = new ArrayList<>();
        Map<String, Long> openFailureSince = new LinkedHashMap<>();
        List<Long> pipelineRecoveries = new ArrayList<>();
        for (String l : lines) {
            String outcome = Json.string(l, "outcome");
            String pipeline = Json.string(l, "pipeline");
            long ended = (long) Json.number(l, "endedAt", 0);
            if ("SUCCEEDED".equals(outcome)) {
                succeeded++;
                Long since = openFailureSince.remove(pipeline);
                if (since != null) {
                    pipelineRecoveries.add(ended - since);
                }
            } else if ("FAILED".equals(outcome) || "ROLLED_BACK".equals(outcome)) {
                openFailureSince.putIfAbsent(pipeline, ended);
            }
            retries += (long) Json.number(l, "retries", 0);
            rollbacks += (long) Json.number(l, "rollbacks", 0);
            fallbacks += (long) Json.number(l, "fallbacks", 0);
            long rec = (long) Json.number(l, "recoveries", 0);
            recoveries += rec;
            stageMttrWeighted += rec * Json.number(l, "stageMttrMs", 0);
            latencies.add((long) Json.number(l, "latencyMs", 0));
        }
        latencies.sort(Long::compare);
        out.put("sessions", n);
        out.put("succeeded", succeeded);
        out.put("successRate", n == 0 ? 0 : round((double) succeeded / n));
        out.put("retriesPerSession", n == 0 ? 0 : round((double) retries / n));
        out.put("rollbacksPerSession", n == 0 ? 0 : round((double) rollbacks / n));
        out.put("fallbacksPerSession", n == 0 ? 0 : round((double) fallbacks / n));
        out.put("stageMttrMs", recoveries == 0 ? 0 : Math.round(stageMttrWeighted / recoveries));
        out.put("pipelineMttrMs", pipelineRecoveries.isEmpty() ? 0
                : pipelineRecoveries.stream().mapToLong(Long::longValue).sum() / pipelineRecoveries.size());
        out.put("latencyP50Ms", percentile(latencies, 0.50));
        out.put("latencyP95Ms", percentile(latencies, 0.95));
        out.put("unrecoveredPipelines", new ArrayList<>(openFailureSince.keySet()));
        return out;
    }

    private static long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(idx, sorted.size() - 1)));
    }

    private static double round(double d) {
        return Math.round(d * 1000.0) / 1000.0;
    }
}
