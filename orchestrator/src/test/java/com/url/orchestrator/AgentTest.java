package com.url.orchestrator;

import com.url.orchestrator.core.AgentOutput;
import com.url.orchestrator.core.Blackboard;
import com.url.orchestrator.core.Model.NonRetryableException;
import com.url.orchestrator.core.Model.Phase;
import com.url.orchestrator.core.Stage;
import com.url.orchestrator.core.StageContext;
import com.url.orchestrator.pipeline.AnalysisAgents;
import com.url.orchestrator.pipeline.ChangeSetAgent;
import com.url.orchestrator.pipeline.QualityAgents;
import com.url.orchestrator.pipeline.Workspace;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static com.url.orchestrator.OrchestratorTest.check;
import static com.url.orchestrator.OrchestratorTest.equal;

/** Behaviour of the concrete SDLC agents against small synthetic workspaces. */
public final class AgentTest {

    private Path ws;
    private final Blackboard board = new Blackboard();

    private StageContext ctx(String stageId, String... reads) {
        Stage s = Stage.builder(stageId, Phase.DESIGN, null).reads(reads).build();
        return new StageContext("t", s, board, ws, ws.resolve("runs/t"), 1, Map.of());
    }

    private void file(String rel, String content) {
        Workspace.write(ws.resolve(rel), content);
    }

    public void testRequirementAnalysisSeparatesResolvedAndOpenAmbiguities() {
        board.put("input.requirement", """
                # Link performance
                ## Requirement
                Users should be able to see how their links are performing.
                ## Assumptions
                - "performing" means total clicks per day and top referrers
                - "see" means a JSON API endpoint
                ## Acceptance criteria
                - `GET /links/{code}/stats` returns daily click counts
                - Response states its freshness in seconds
                """, "human");
        AgentOutput out = new AnalysisAgents.RequirementAnalysis().run(ctx("requirements", "input.requirement"));
        equal(2, out.values().get("requirements.criteria").lines().count(), "criteria");
        String open = out.values().get("requirements.ambiguities");
        check(!open.contains("'performing'") && !open.contains("'see'"), "resolved terms must not be open: " + open);
        check(open.contains("'users'") && open.contains("'their'"), "unresolved terms must be open: " + open);
        check(out.escalation() != null, "assumptions require sign-off");
    }

    public void testRequirementWithoutCriteriaProducesNoCriteria() {
        board.put("input.requirement", "# Vague\nMake links faster.\n", "human");
        AgentOutput out = new AnalysisAgents.RequirementAnalysis().run(ctx("requirements", "input.requirement"));
        check(out.values().get("requirements.criteria").isBlank(), "no criteria → the stage's exit gate fails");
    }

    public void testDecompositionInsertsSecurityReviewForProtectedComponents() {
        board.put("requirements.criteria", "Add an owner column to the link table\nStats endpoint returns 403 for a non-owner", "requirements");
        AgentOutput out = new AnalysisAgents.TaskDecomposition().run(ctx("decompose", "requirements.criteria"));
        check(out.planChanges().stream().anyMatch(pc -> pc.stageId().equals("security-review") && pc.blocks().contains("implement")),
                "protected components must trigger a security review");
        String comps = out.values().get("decompose.components");
        check(comps.indexOf("db-migration") < comps.indexOf("web-api"), "schema sequenced before API: " + comps);
    }

    public void testDecompositionDoesNotReplanForUnprotectedWork() {
        board.put("requirements.criteria", "Redirect returns 410 for an expired link", "requirements");
        AgentOutput out = new AnalysisAgents.TaskDecomposition().run(ctx("decompose", "requirements.criteria"));
        check(out.planChanges().isEmpty(), "no re-plan expected");
    }

    public void testImpactAnalysisFindsProtectedFilesAndTests() {
        file("src/main/java/com/x/security/AuthorizationPolicy.java", "class AuthorizationPolicy {}");
        file("src/main/java/com/x/web/LinkController.java", "class LinkController {}");
        file("src/main/java/com/x/web/RedirectController.java", "class RedirectController {}");
        file("src/test/java/com/x/security/AuthorizationPolicyTest.java", "class T {}");
        board.put("requirements.criteria", "Only the owner may delete a link via the API", "requirements");
        AgentOutput out = new AnalysisAgents.ImpactAnalysis().run(ctx("impact", "requirements.criteria"));
        check(out.values().get("impact.protected").contains("AuthorizationPolicy.java"), out.values().get("impact.protected"));
        check(out.values().get("impact.tests").contains("AuthorizationPolicyTest"), out.values().get("impact.tests"));
    }

    public void testSecurityReviewFlagsDestructiveMigration() {
        file("src/main/resources/db/migration/V1__init.sql", "CREATE TABLE link (id BIGINT);");
        file("src/main/resources/db/migration/V2__bad.sql", "ALTER TABLE link ADD COLUMN owner BIGINT NOT NULL;\nALTER TABLE link DROP COLUMN legacy;");
        board.put("impact.protected", "src/main/resources/db/migration/V2__bad.sql", "impact");
        AgentOutput out = new AnalysisAgents.SecurityReview().run(ctx("security-review", "impact.protected"));
        String f = out.values().get("security-review.findings");
        check(f.contains("Destructive DDL") && f.contains("NOT NULL column"), f);
        check(out.escalation() != null, "findings escalate to a human");
    }

    public void testStaticAnalysisCatchesLoggerForMissingPackage() {
        file("src/main/java/com/url/shortener/App.java", "package com.url.shortener; class App {}");
        file("src/main/resources/application.yml", "logging:\n  level:\n    com.schwab.shortener: INFO\n");
        try {
            new QualityAgents.StaticAnalysisAgent().run(ctx("static-analysis", "implement.tree"));
            throw new AssertionError("misconfigured logger must be reported");
        } catch (NonRetryableException e) {
            check(e.getMessage().contains("com.schwab.shortener"), e.getMessage());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    public void testStaticAnalysisCatchesCommittedSecret() {
        file("src/main/resources/application.yml", "spring:\n  password: \"hunter2hunter2\"\n");
        try {
            new QualityAgents.StaticAnalysisAgent().run(ctx("static-analysis", "implement.tree"));
            throw new AssertionError("secret must be reported");
        } catch (NonRetryableException e) {
            check(e.getMessage().contains("secret") && !e.getMessage().contains("hunter2hunter2"), e.getMessage());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    public void testDocsCheckerReportsBrokenLinksAndPaths() {
        file("README.md", "See [arch](docs/architecture.md) and [gone](docs/missing.md) and `.github/workflows/ci.yml`.");
        file("docs/architecture.md", "# Arch");
        try {
            new QualityAgents.DocsConsistencyAgent().run(ctx("docs", "implement.tree"));
            throw new AssertionError("broken references must fail the docs gate");
        } catch (NonRetryableException e) {
            check(e.getMessage().contains("docs/missing.md") && e.getMessage().contains("ci.yml"), e.getMessage());
            check(!e.getMessage().contains("architecture.md"), "valid link reported: " + e.getMessage());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    public void testDeferToCiRefusesWhenCiDoesNotRunTheCommand() {
        file(".github/workflows/ci.yml", "steps:\n  - run: mvn -B test\n");
        try {
            new QualityAgents.DeferToCiAgent("mvn -B verify").run(ctx("integration-tests"));
            throw new AssertionError("deferral to a CI that does not run the gate is a skip in disguise");
        } catch (NonRetryableException e) {
            check(e.getMessage().contains("does not run"), e.getMessage());
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    public void testChangeSetAppliesAndRollsBack() throws Exception {
        file("src/main/java/A.java", "original");
        Path cs = Files.createTempDirectory("cs");
        Workspace.write(cs.resolve("src/main/java/A.java"), "changed");
        Workspace.write(cs.resolve("src/main/java/B.java"), "new");
        board.put("input.changeset", cs.toString(), "human");
        board.put("design.doc", "d", "design");
        ChangeSetAgent agent = new ChangeSetAgent();
        StageContext c = ctx("implement", "input.changeset", "design.doc", "input.workspace-hash");
        AgentOutput out = agent.run(c);
        equal("changed", Files.readString(ws.resolve("src/main/java/A.java")), "applied");
        check(Files.exists(ws.resolve("src/main/java/B.java")), "added");
        check(out.values().get("implement.files").contains("A src/main/java/B.java"), out.values().get("implement.files"));
        agent.rollback(c);
        equal("original", Files.readString(ws.resolve("src/main/java/A.java")), "restored");
        check(!Files.exists(ws.resolve("src/main/java/B.java")), "added file removed");
    }

    public void testChangeSetRejectsPathsOutsidePermittedRoots() throws Exception {
        Path cs = Files.createTempDirectory("cs");
        Workspace.write(cs.resolve(".github/workflows/ci.yml"), "evil");
        board.put("input.changeset", cs.toString(), "human");
        board.put("design.doc", "d", "design");
        try {
            new ChangeSetAgent().run(ctx("implement", "input.changeset", "design.doc"));
            throw new AssertionError("CI config is not a permitted change-set target");
        } catch (NonRetryableException e) {
            check(e.getMessage().contains("outside permitted roots"), e.getMessage());
        }
        check(!Files.exists(ws.resolve(".github/workflows/ci.yml")), "nothing applied");
    }

    static int runAll(List<String> failures) throws Exception {
        int passed = 0;
        Method[] methods = AgentTest.class.getDeclaredMethods();
        Arrays.sort(methods, Comparator.comparing(Method::getName));
        for (Method m : methods) {
            if (!m.getName().startsWith("test")) {
                continue;
            }
            AgentTest t = new AgentTest();
            t.ws = Files.createTempDirectory("agent-test");
            try {
                m.invoke(t);
                passed++;
                System.out.println("  PASS AgentTest." + m.getName());
            } catch (InvocationTargetException e) {
                failures.add("AgentTest." + m.getName() + ": " + e.getCause());
                System.out.println("  FAIL AgentTest." + m.getName() + " — " + e.getCause());
            }
        }
        return passed;
    }
}
