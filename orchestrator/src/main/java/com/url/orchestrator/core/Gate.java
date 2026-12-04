package com.url.orchestrator.core;

import com.url.orchestrator.core.Model.GateResult;

/**
 * An entry or exit condition on a stage. Entry gates see no output; exit gates see the
 * agent's output and decide whether it is acceptable. A failing exit gate counts as a
 * failed attempt, so it is retried like any other failure.
 */
public final class Gate {

    @FunctionalInterface
    public interface Check {
        GateResult check(StageContext ctx, AgentOutput output);
    }

    private final String name;
    private final Check check;

    private Gate(String name, Check check) {
        this.name = name;
        this.check = check;
    }

    public static Gate of(String name, Check check) {
        return new Gate(name, check);
    }

    public String name() {
        return name;
    }

    public GateResult evaluate(StageContext ctx, AgentOutput output) {
        try {
            GateResult r = check.check(ctx, output);
            if (r == null) {
                return GateResult.fail("gate returned no result");
            }
            return r.detail() == null ? new GateResult(r.passed(), "") : r;
        } catch (RuntimeException e) {
            // A gate that throws has not passed. Never fail open on a gate.
            return GateResult.fail("gate error: " + e.getMessage());
        }
    }

    /** Entry gate: an upstream value must exist and be non-empty. */
    public static Gate requires(String key) {
        return of("requires " + key, (ctx, out) -> {
            String v = ctx.read(key);
            return v == null || v.isBlank()
                    ? GateResult.fail(key + " is missing")
                    : GateResult.pass(key + " present");
        });
    }

    /** Exit gate: the agent must have produced this value. */
    public static Gate produces(String key) {
        return of("produces " + key, (ctx, out) -> out != null && out.values().containsKey(key)
                && !out.values().get(key).isBlank()
                ? GateResult.pass(key + " produced")
                : GateResult.fail(key + " not produced"));
    }
}
