package com.url.orchestrator.core;

import java.util.List;

/** A named SDLC plan: the initial graph, plus the stages agents may add while it runs. */
public interface Pipeline {

    String name();

    List<Stage> stages();

    /**
     * Builds a stage that an agent asked to insert at run time. Only ids the pipeline knows
     * are accepted: agents may re-plan, but only within a vocabulary humans have reviewed.
     *
     * @return the stage, or null if the id is not a permitted dynamic stage
     */
    default Stage dynamicStage(String id) {
        return null;
    }
}
