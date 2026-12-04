package com.url.orchestrator.core;

/**
 * Small value types shared across the engine. Kept together because each is a handful of
 * lines and they only make sense as a set.
 */
public final class Model {

    private Model() {
    }

    /** SDLC lifecycle phase a stage belongs to. Used for reporting and by policies. */
    public enum Phase {
        REQUIREMENTS, DESIGN, IMPLEMENTATION, TESTING, DOCUMENTATION, RELEASE
    }

    /** Impact of a stage's action. Drives change-control policy. */
    public enum Risk {
        LOW, MEDIUM, HIGH
    }

    public enum StageStatus {
        /** Not yet started in this run. */
        PENDING,
        /** Completed in an earlier session, but an upstream input changed; must be revalidated. */
        STALE,
        RUNNING,
        SUCCEEDED,
        /** Completed via a fallback whose degraded result a human explicitly waived. */
        WAIVED,
        FAILED,
        /** Halted by policy or awaiting a human approval; resumable. */
        BLOCKED,
        /** A dependency failed or was blocked, so this stage was never attempted. */
        SKIPPED,
        /** Not attempted because the run was safe-stopped. */
        STOPPED,
        /** Completed, then compensated because a later critical stage failed. */
        ROLLED_BACK;

        public boolean satisfiesDependency() {
            return this == SUCCEEDED || this == WAIVED;
        }

        public boolean isTerminalFailure() {
            return this == FAILED || this == BLOCKED || this == SKIPPED || this == STOPPED || this == ROLLED_BACK;
        }
    }

    public enum RunStatus {
        SUCCEEDED,
        /** Halted at a human checkpoint; resume once the approval is recorded. */
        AWAITING_APPROVAL,
        /** Halted by the kill switch, the run deadline or a policy block. Nothing was undone. */
        SAFE_STOPPED,
        /** A critical stage failed and completed work was compensated. */
        ROLLED_BACK,
        /** A critical stage failed and compensation itself failed: manual intervention needed. */
        FAILED
    }

    /** Result of an entry or exit gate. */
    public record GateResult(boolean passed, String detail) {
        public static GateResult pass(String detail) {
            return new GateResult(true, detail);
        }

        public static GateResult fail(String detail) {
            return new GateResult(false, detail);
        }
    }

    /**
     * A decision an agent made, with the context entries it was based on. Recorded with the
     * version of each input at decision time, which is what makes lineage reconstructable.
     */
    public record Decision(String statement, String rationale, java.util.List<String> basedOn) {
    }

    /** An agent's request to add a stage to the running plan, gating existing stages on it. */
    public record PlanChange(String stageId, java.util.List<String> blocks, String reason) {
    }

    /** Thrown by agents for failures that a retry cannot fix (missing tool, bad input). */
    public static final class NonRetryableException extends Exception {
        public NonRetryableException(String message) {
            super(message);
        }
    }
}
