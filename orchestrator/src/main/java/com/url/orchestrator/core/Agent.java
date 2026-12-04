package com.url.orchestrator.core;

/**
 * A unit of autonomous work. Agents read only the context keys their stage declares,
 * write only into their stage's namespace, and never decide whether their own output is
 * acceptable: gates, policies and humans do that.
 */
public interface Agent {

    String name();

    AgentOutput run(StageContext ctx) throws Exception;

    /** Compensating action for a completed stage. */
    interface Rollback {
        void rollback(StageContext ctx) throws Exception;
    }
}
