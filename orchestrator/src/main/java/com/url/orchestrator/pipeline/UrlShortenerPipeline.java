package com.url.orchestrator.pipeline;

import com.url.orchestrator.core.Gate;
import com.url.orchestrator.core.Model.GateResult;
import com.url.orchestrator.core.Model.Phase;
import com.url.orchestrator.core.Model.Risk;
import com.url.orchestrator.core.Pipeline;
import com.url.orchestrator.core.Stage;
import com.url.orchestrator.pipeline.AnalysisAgents.DesignSynthesis;
import com.url.orchestrator.pipeline.AnalysisAgents.ImpactAnalysis;
import com.url.orchestrator.pipeline.AnalysisAgents.RequirementAnalysis;
import com.url.orchestrator.pipeline.AnalysisAgents.SecurityReview;
import com.url.orchestrator.pipeline.AnalysisAgents.TaskDecomposition;
import com.url.orchestrator.pipeline.QualityAgents.DeferToCiAgent;
import com.url.orchestrator.pipeline.QualityAgents.DocsConsistencyAgent;
import com.url.orchestrator.pipeline.QualityAgents.ReleaseReadinessAgent;
import com.url.orchestrator.pipeline.QualityAgents.ShellAgent;
import com.url.orchestrator.pipeline.QualityAgents.StaticAnalysisAgent;
import com.url.orchestrator.pipeline.QualityAgents.VerificationHarnessAgent;

import java.time.Duration;
import java.util.List;

/**
 * The SDLC graph for changes to the URL shortener.
 *
 * <pre>
 *                      ┌─ decompose ─┐
 *   requirements ──────┤             ├── design ──[security-review]── implement ─┬─ unit-tests ── integration-tests ─┐
 *                      └─ impact ────┘                                            ├─ static-analysis ────────────────┼─ release-readiness
 *                                                                                 └─ docs ───────────────────────────┘
 * </pre>
 *
 * {@code security-review} is not in the initial plan: the decomposition agent inserts it
 * when the requirement touches protected components.
 */
public final class UrlShortenerPipeline implements Pipeline {

    public static final String NAME = "url-shortener-sdlc";
    private static final List<String> RELEASE_GATES = List.of("unit-tests", "integration-tests", "static-analysis", "docs");

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public List<Stage> stages() {
        ChangeSetAgent changeSet = new ChangeSetAgent();
        return List.of(
                Stage.builder("requirements", Phase.REQUIREMENTS, new RequirementAnalysis())
                        .describe("Normalise the requirement: acceptance criteria, assumptions, open ambiguities")
                        .reads("input.requirement")
                        .entry(Gate.requires("input.requirement"))
                        .exit(Gate.of("has testable acceptance criteria", (ctx, out) ->
                                out.values().getOrDefault("requirements.criteria", "").isBlank()
                                        ? GateResult.fail("no bulleted criteria under an 'Acceptance criteria' heading - cannot normalise")
                                        : GateResult.pass("criteria present")))
                        .retries(1, 0)
                        .build(),

                Stage.builder("decompose", Phase.DESIGN, new TaskDecomposition())
                        .describe("Decompose criteria into sequenced tasks; re-plan if protected components are in scope")
                        .after("requirements")
                        .reads("requirements.criteria")
                        .exit(Gate.produces("decompose.tasks"))
                        .build(),

                Stage.builder("impact", Phase.DESIGN, new ImpactAnalysis())
                        .describe("Brownfield impact analysis over the real source tree")
                        .after("requirements")
                        .reads("requirements.criteria", "input.workspace-hash")
                        .exit(Gate.produces("impact.files"))
                        .build(),

                Stage.builder("design", Phase.DESIGN, new DesignSynthesis())
                        .describe("Synthesise a design note from both analysis branches")
                        .risk(Risk.MEDIUM)
                        .after("decompose", "impact")
                        .reads("requirements.title", "requirements.criteria", "requirements.assumptions", "requirements.ambiguities",
                                "decompose.tasks", "decompose.components", "impact.files")
                        .exit(Gate.produces("design.doc"))
                        .signoff()
                        .build(),

                Stage.builder("implement", Phase.IMPLEMENTATION, changeSet)
                        .describe("Apply the change set (snapshotting every file) or validate the working tree")
                        .risk(Risk.MEDIUM)
                        .after("design")
                        .reads("input.changeset", "input.workspace-hash", "design.doc", "impact.protected")
                        .exit(Gate.produces("implement.tree"))
                        .mayWrite(ChangeSetAgent.ALLOWED_ROOTS.toArray(String[]::new))
                        .rollback(changeSet)
                        .retries(1, 0)
                        .build(),

                Stage.builder("unit-tests", Phase.TESTING, new ShellAgent("maven-test", List.of("mvn", "-B", "test"), List.of(), Duration.ofMinutes(20)))
                        .describe("Unit tests; falls back to the verification harness, then to a CI deferral")
                        .after("implement")
                        .reads("implement.tree")
                        .fallback(new VerificationHarnessAgent())
                        .fallback(new DeferToCiAgent("mvn -B verify"))
                        .retries(2, 1000)
                        .build(),

                Stage.builder("static-analysis", Phase.TESTING, new StaticAnalysisAgent())
                        .describe("Secret scan and configuration consistency")
                        .after("implement")
                        .reads("implement.tree")
                        .retries(1, 0)
                        .build(),

                Stage.builder("docs", Phase.DOCUMENTATION, new DocsConsistencyAgent())
                        .describe("Every doc link and referenced path resolves")
                        .after("implement")
                        .reads("implement.tree")
                        .retries(1, 0)
                        .build(),

                Stage.builder("integration-tests", Phase.TESTING,
                                new ShellAgent("maven-verify", List.of("mvn", "-B", "verify"), List.of("docker"), Duration.ofMinutes(30)))
                        .describe("Testcontainers integration tests against real Postgres and Redis")
                        .after("unit-tests")
                        .reads("implement.tree")
                        .fallback(new DeferToCiAgent("mvn -B verify"))
                        .retries(2, 2000)
                        .build(),

                Stage.builder("release-readiness", Phase.RELEASE, new ReleaseReadinessAgent(RELEASE_GATES))
                        .describe("Join all quality branches; produce the release position for human sign-off")
                        .risk(Risk.MEDIUM)
                        .after("integration-tests", "static-analysis", "docs")
                        .reads(releaseReads())
                        .exit(Gate.produces("release-readiness.decision"))
                        .signoff()
                        .retries(1, 0)
                        .build());
    }

    @Override
    public Stage dynamicStage(String id) {
        if ("security-review".equals(id)) {
            return Stage.builder("security-review", Phase.DESIGN, new SecurityReview())
                    .describe("Review protected components (authorisation, migrations) before implementation")
                    .risk(Risk.HIGH)
                    .after("design")
                    .reads("impact.protected", "design.doc", "input.workspace-hash")
                    .exit(Gate.produces("security-review.report"))
                    .retries(1, 0)
                    .build();
        }
        return null;
    }

    private static String[] releaseReads() {
        List<String> keys = new java.util.ArrayList<>(List.of("implement.tree"));
        for (String g : RELEASE_GATES) {
            keys.add(g + ".result");
            keys.add(g + ".tested-tree");
        }
        return keys.toArray(String[]::new);
    }
}
