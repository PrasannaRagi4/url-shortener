package com.url.orchestrator.governance;

import com.url.orchestrator.core.AgentOutput;
import com.url.orchestrator.core.Stage;
import com.url.orchestrator.core.StageContext;

/**
 * A guardrail evaluated by the engine around every stage. Policies are not agents: they
 * cannot be skipped, retried around, or overridden by an agent's own output.
 */
public interface Policy {

    enum Category { SECURITY, COMPLIANCE, CHANGE_CONTROL }

    enum Checkpoint { PRE_EXECUTION, POST_EXECUTION }

    enum Verdict { ALLOW, REQUIRE_APPROVAL, BLOCK }

    record Result(Verdict verdict, String reason) {
        public static Result allow() {
            return new Result(Verdict.ALLOW, "");
        }

        public static Result approval(String reason) {
            return new Result(Verdict.REQUIRE_APPROVAL, reason);
        }

        public static Result block(String reason) {
            return new Result(Verdict.BLOCK, reason);
        }
    }

    String name();

    Category category();

    /** @param output null at {@link Checkpoint#PRE_EXECUTION} */
    Result evaluate(Checkpoint checkpoint, Stage stage, StageContext ctx, AgentOutput output);
}
