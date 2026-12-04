package com.url.orchestrator.core;

import com.url.orchestrator.core.Model.Phase;
import com.url.orchestrator.core.Model.Risk;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Immutable definition of one node in the SDLC dependency graph. */
public final class Stage {

    private final String id;
    private final String description;
    private final Phase phase;
    private final Risk risk;
    private final List<String> dependsOn;
    private final List<String> reads;
    private final Agent agent;
    private final List<Agent> fallbacks;
    private final List<Gate> entryGates;
    private final List<Gate> exitGates;
    private final int maxAttempts;
    private final long backoffMillis;
    private final Agent.Rollback rollback;
    private final boolean preApproval;
    private final boolean signoff;
    private final boolean critical;
    private final List<String> writeScope;

    private Stage(Builder b) {
        this.id = b.id;
        this.description = b.description;
        this.phase = b.phase;
        this.risk = b.risk;
        this.dependsOn = List.copyOf(b.dependsOn);
        this.reads = List.copyOf(b.reads);
        this.agent = b.agent;
        this.fallbacks = List.copyOf(b.fallbacks);
        this.entryGates = List.copyOf(b.entryGates);
        this.exitGates = List.copyOf(b.exitGates);
        this.maxAttempts = b.maxAttempts;
        this.backoffMillis = b.backoffMillis;
        this.rollback = b.rollback;
        this.preApproval = b.preApproval;
        this.signoff = b.signoff;
        this.critical = b.critical;
        this.writeScope = List.copyOf(b.writeScope);
    }

    public static Builder builder(String id, Phase phase, Agent agent) {
        return new Builder(id, phase, agent);
    }

    public String id() { return id; }
    public String description() { return description; }
    public Phase phase() { return phase; }
    public Risk risk() { return risk; }
    public List<String> dependsOn() { return dependsOn; }
    public List<String> reads() { return reads; }
    public Agent agent() { return agent; }
    public List<Agent> fallbacks() { return fallbacks; }
    public List<Gate> entryGates() { return entryGates; }
    public List<Gate> exitGates() { return exitGates; }
    public int maxAttempts() { return maxAttempts; }
    public long backoffMillis() { return backoffMillis; }
    public Agent.Rollback rollback() { return rollback; }
    /** Human approval required before the action runs. */
    public boolean preApproval() { return preApproval; }
    /** Human sign-off required on the output before it is accepted. */
    public boolean signoff() { return signoff; }
    /** A critical failure stops the run and triggers rollback; a non-critical one only skips dependents. */
    public boolean critical() { return critical; }
    /** Workspace-relative path prefixes the agent may write to, in addition to its stage dir. */
    public List<String> writeScope() { return writeScope; }

    public static final class Builder {
        private final String id;
        private final Phase phase;
        private final Agent agent;
        private String description = "";
        private Risk risk = Risk.LOW;
        private final List<String> dependsOn = new ArrayList<>();
        private final List<String> reads = new ArrayList<>();
        private final List<Agent> fallbacks = new ArrayList<>();
        private final List<Gate> entryGates = new ArrayList<>();
        private final List<Gate> exitGates = new ArrayList<>();
        private int maxAttempts = 2;
        private long backoffMillis = 250;
        private Agent.Rollback rollback;
        private boolean preApproval;
        private boolean signoff;
        private boolean critical = true;
        private final List<String> writeScope = new ArrayList<>();

        private Builder(String id, Phase phase, Agent agent) {
            if (id == null || !id.matches("[a-z][a-z0-9-]*")) {
                throw new IllegalArgumentException("stage id must be kebab-case: " + id);
            }
            this.id = id;
            this.phase = phase;
            this.agent = agent;
        }

        public Builder describe(String d) { this.description = d; return this; }
        public Builder risk(Risk r) { this.risk = r; return this; }
        public Builder after(String... ids) { dependsOn.addAll(Arrays.asList(ids)); return this; }
        public Builder reads(String... keys) { reads.addAll(Arrays.asList(keys)); return this; }
        public Builder fallback(Agent a) { fallbacks.add(a); return this; }
        public Builder entry(Gate g) { entryGates.add(g); return this; }
        public Builder exit(Gate g) { exitGates.add(g); return this; }
        public Builder rollback(Agent.Rollback r) { this.rollback = r; return this; }
        public Builder preApproval() { this.preApproval = true; return this; }
        public Builder signoff() { this.signoff = true; return this; }
        public Builder nonCritical() { this.critical = false; return this; }
        public Builder mayWrite(String... prefixes) { writeScope.addAll(Arrays.asList(prefixes)); return this; }

        public Builder retries(int maxAttempts, long backoffMillis) {
            if (maxAttempts < 1 || maxAttempts > 5) {
                throw new IllegalArgumentException("maxAttempts must be within 1..5 (bounded retries)");
            }
            this.maxAttempts = maxAttempts;
            this.backoffMillis = backoffMillis;
            return this;
        }

        public Stage build() {
            return new Stage(this);
        }
    }

    @Override
    public String toString() {
        return id;
    }
}
