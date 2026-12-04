package com.url.orchestrator.core;

import com.url.orchestrator.core.Model.Decision;
import com.url.orchestrator.core.Model.PlanChange;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What an agent hands back. Mutable builder while the agent runs; read-only afterwards. */
public final class AgentOutput {

    private final String summary;
    private final Map<String, String> values = new LinkedHashMap<>();
    private final List<Path> artifacts = new ArrayList<>();
    private final List<Decision> decisions = new ArrayList<>();
    private final List<PlanChange> planChanges = new ArrayList<>();
    private String escalation;
    private boolean degraded;

    private AgentOutput(String summary) {
        this.summary = summary == null ? "" : summary;
    }

    public static AgentOutput of(String summary) {
        return new AgentOutput(summary);
    }

    /** Publishes a value to the shared context. The key must be in the stage's namespace. */
    public AgentOutput put(String key, String value) {
        values.put(key, value == null ? "" : value);
        return this;
    }

    /** Declares a file the agent wrote. Checked against the stage's write scope by policy. */
    public AgentOutput artifact(Path path) {
        artifacts.add(path.toAbsolutePath().normalize());
        return this;
    }

    public AgentOutput decide(String statement, String rationale, String... basedOn) {
        decisions.add(new Decision(statement, rationale, Arrays.asList(basedOn)));
        return this;
    }

    /** Asks for human sign-off on this output before it is accepted. */
    public AgentOutput escalate(String reason) {
        this.escalation = reason;
        return this;
    }

    /** Marks the result as a degraded substitute (set on fallback output); requires a waiver. */
    public AgentOutput degraded() {
        this.degraded = true;
        return this;
    }

    /** Requests a new stage be inserted into the plan, gating the named pending stages. */
    public AgentOutput addStage(String stageId, String reason, String... blocks) {
        planChanges.add(new PlanChange(stageId, Arrays.asList(blocks), reason));
        return this;
    }

    public String summary() {
        return summary;
    }

    public Map<String, String> values() {
        return Collections.unmodifiableMap(values);
    }

    public List<Path> artifacts() {
        return Collections.unmodifiableList(artifacts);
    }

    public List<Decision> decisions() {
        return Collections.unmodifiableList(decisions);
    }

    public List<PlanChange> planChanges() {
        return Collections.unmodifiableList(planChanges);
    }

    public String escalation() {
        return escalation;
    }

    public boolean isDegraded() {
        return degraded;
    }
}
