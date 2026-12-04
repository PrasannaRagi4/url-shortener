package com.url.orchestrator.pipeline;

import com.url.orchestrator.core.Agent;
import com.url.orchestrator.core.AgentOutput;
import com.url.orchestrator.core.StageContext;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Agents for the front half of the lifecycle: requirements, decomposition, codebase impact,
 * design and security review. Deterministic by design - every output can be re-derived from
 * its inputs, which is what makes the fingerprint-based re-planning sound. An LLM-backed
 * agent can replace any of them behind the same {@link Agent} contract; the gates, policies
 * and approvals around it do not change.
 */
public final class AnalysisAgents {

    private AnalysisAgents() {
    }

    /** Words that make a requirement untestable until someone pins down what they mean. */
    static final Map<String, String> VAGUE_TERMS = new LinkedHashMap<>();

    static {
        VAGUE_TERMS.put("performing", "which metric: clicks, uniques, conversions, geography?");
        VAGUE_TERMS.put("performance", "latency, throughput, or business performance?");
        VAGUE_TERMS.put("fast", "what latency target, at what percentile and load?");
        VAGUE_TERMS.put("quickly", "what latency or freshness target?");
        VAGUE_TERMS.put("real-time", "what freshness bound in seconds?");
        VAGUE_TERMS.put("scalable", "to what volume?");
        VAGUE_TERMS.put("users", "which principal - anonymous visitor, API key holder, admin?");
        VAGUE_TERMS.put("their", "ownership must be defined before 'their' is enforceable");
        VAGUE_TERMS.put("see", "API, dashboard, export, or scheduled report?");
        VAGUE_TERMS.put("easy", "measured how?");
        VAGUE_TERMS.put("appropriate", "by whose criteria?");
        VAGUE_TERMS.put("secure", "against which threat model?");
        VAGUE_TERMS.put("etc", "the list must be closed to be testable");
        VAGUE_TERMS.put("some", "how many?");
        VAGUE_TERMS.put("should", "mandatory or optional?");
    }

    // ------------------------------------------------------------------ requirements

    /** Normalises a free-text requirement into criteria, assumptions and open ambiguities. */
    public static final class RequirementAnalysis implements Agent {
        @Override
        public String name() {
            return "requirement-analyst";
        }

        @Override
        public AgentOutput run(StageContext ctx) {
            String text = ctx.read("input.requirement");
            if (text == null || text.isBlank()) {
                return AgentOutput.of("empty requirement");
            }
            Map<String, List<String>> sections = sections(text);
            String title = text.lines().filter(l -> l.startsWith("# ")).map(l -> l.substring(2).trim()).findFirst().orElse("Untitled requirement");
            List<String> statement = sections.getOrDefault("requirement", sections.getOrDefault("", List.of()));
            List<String> criteria = bullets(section(sections, "acceptance"));
            List<String> assumptions = bullets(section(sections, "assumption"));
            List<String> outOfScope = bullets(section(sections, "out of scope"));

            String assumptionText = String.join("\n", assumptions).toLowerCase(Locale.ROOT);
            List<String> unresolved = new ArrayList<>();
            List<String> resolved = new ArrayList<>();
            List<String> scanned = new ArrayList<>(statement);
            scanned.addAll(criteria);
            for (Map.Entry<String, String> term : VAGUE_TERMS.entrySet()) {
                Pattern p = Pattern.compile("\\b" + Pattern.quote(term.getKey()) + "\\b", Pattern.CASE_INSENSITIVE);
                for (String line : scanned) {
                    if (p.matcher(line).find()) {
                        String item = "'" + term.getKey() + "' - " + term.getValue();
                        if (p.matcher(assumptionText).find()) {
                            resolved.add(item);
                        } else {
                            unresolved.add(item + " (in: \"" + abbreviate(line.trim()) + "\")");
                        }
                        break;
                    }
                }
            }
            List<String> untestable = criteria.stream()
                    .filter(c -> VAGUE_TERMS.keySet().stream().anyMatch(t -> Pattern.compile("\\b" + Pattern.quote(t) + "\\b", Pattern.CASE_INSENSITIVE).matcher(c).find()))
                    .toList();

            StringBuilder spec = new StringBuilder("# Normalised requirement: ").append(title).append("\n\n");
            spec.append("## Statement\n\n").append(String.join("\n", statement).trim()).append("\n\n");
            spec.append("## Acceptance criteria\n\n");
            for (int i = 0; i < criteria.size(); i++) {
                spec.append("- AC").append(i + 1).append(": ").append(criteria.get(i)).append('\n');
            }
            spec.append("\n## Assumptions (require requester sign-off)\n\n");
            assumptions.forEach(a -> spec.append("- ").append(a).append('\n'));
            spec.append("\n## Ambiguities resolved by an assumption\n\n");
            resolved.forEach(a -> spec.append("- ").append(a).append('\n'));
            spec.append("\n## Ambiguities still open\n\n");
            unresolved.forEach(a -> spec.append("- ").append(a).append('\n'));
            spec.append("\n## Out of scope\n\n");
            outOfScope.forEach(a -> spec.append("- ").append(a).append('\n'));
            Path specFile = Workspace.write(ctx.stageDir().resolve("normalised-requirement.md"), spec.toString());

            AgentOutput out = AgentOutput.of(criteria.size() + " criteria, " + assumptions.size() + " assumptions, "
                            + unresolved.size() + " open ambiguities")
                    .put("requirements.title", title)
                    .put("requirements.criteria", String.join("\n", criteria))
                    .put("requirements.assumptions", String.join("\n", assumptions))
                    .put("requirements.ambiguities", String.join("\n", unresolved))
                    .put("requirements.spec", specFile.toString())
                    .artifact(specFile)
                    .decide("Normalised requirement into " + criteria.size() + " acceptance criteria",
                            "Only bulleted criteria under an 'Acceptance' heading are treated as testable", "input.requirement");
            for (String a : assumptions) {
                out.decide("Assumption applied: " + a, "Stated in the requirement; recorded so it is falsifiable", "input.requirement");
            }
            if (!untestable.isEmpty()) {
                out.decide("Flagged " + untestable.size() + " criteria containing vague terms",
                        "A criterion with an unbounded term cannot be verified by a test", "input.requirement");
            }
            if (!assumptions.isEmpty() || !unresolved.isEmpty()) {
                out.escalate(assumptions.size() + " assumption(s) need requester sign-off; "
                        + unresolved.size() + " ambiguity(ies) remain open");
            }
            return out;
        }
    }

    // ------------------------------------------------------------------ decomposition

    /** Turns criteria into sequenced tasks, ordered by architectural dependency. Can re-plan. */
    public static final class TaskDecomposition implements Agent {
        @Override
        public String name() {
            return "task-decomposer";
        }

        @Override
        public AgentOutput run(StageContext ctx) {
            List<String> criteria = lines(ctx.read("requirements.criteria"));
            record Task(String id, String text, Components component) {
            }
            List<Task> tasks = new ArrayList<>();
            Set<Components> all = new LinkedHashSet<>();
            int n = 0;
            for (int i = 0; i < criteria.size(); i++) {
                Set<Components> cs = Components.classify(criteria.get(i));
                if (cs.isEmpty()) {
                    cs = Set.of(Components.LINK_CORE);
                }
                for (Components c : Components.ordered(cs)) {
                    tasks.add(new Task("T" + (++n), "AC" + (i + 1) + " → " + c.label() + ": " + criteria.get(i), c));
                    all.add(c);
                }
            }
            if (!all.contains(Components.DOCS)) {
                tasks.add(new Task("T" + (++n), "Update README / ADR for the change", Components.DOCS));
                all.add(Components.DOCS);
            }
            StringBuilder md = new StringBuilder("| Task | Component | Depends on | Work | Tests |\n|---|---|---|---|---|\n");
            for (Task t : tasks) {
                String depends = tasks.stream()
                        .filter(o -> o.component().order() < t.component().order())
                        .map(Task::id).collect(Collectors.joining(", "));
                md.append("| ").append(t.id()).append(" | ").append(t.component().label()).append(" | ")
                        .append(depends.isEmpty() ? "-" : depends).append(" | ").append(t.text().replace("|", "\\|"))
                        .append(" | ").append(t.component() == Components.DOCS ? "docs-consistency gate" : "unit + integration").append(" |\n");
            }
            Path f = Workspace.write(ctx.stageDir().resolve("tasks.md"), md.toString());
            AgentOutput out = AgentOutput.of(tasks.size() + " tasks across " + all.size() + " components")
                    .put("decompose.tasks", md.toString())
                    .put("decompose.components", Components.ordered(all).stream().map(Components::label).collect(Collectors.joining(",")))
                    .artifact(f)
                    .decide("Sequenced tasks by component order (schema → security/cache → services → API → docs)",
                            "Lower layers must exist before code that depends on them", "requirements.criteria");
            if (all.stream().anyMatch(Components::isProtected)) {
                out.addStage("security-review",
                        "criteria touch protected components " + all.stream().filter(Components::isProtected).map(Components::label).toList(),
                        "implement");
            }
            return out;
        }
    }

    // ------------------------------------------------------------------ impact analysis

    /** Brownfield codebase reasoning: which real files, tests and protected areas are affected. */
    public static final class ImpactAnalysis implements Agent {
        private static final Pattern IDENTIFIER = Pattern.compile("`([A-Z][A-Za-z0-9]+)`");

        @Override
        public String name() {
            return "impact-analyst";
        }

        @Override
        public AgentOutput run(StageContext ctx) {
            String criteria = ctx.read("requirements.criteria");
            Set<Components> components = Components.classify(criteria);
            Set<String> named = new LinkedHashSet<>();
            Matcher m = IDENTIFIER.matcher(criteria == null ? "" : criteria);
            while (m.find()) {
                named.add(m.group(1));
            }
            Path ws = ctx.workspace();
            List<Path> mainFiles = Workspace.files(ws, List.of("src/main"));
            List<Path> testFiles = Workspace.files(ws, List.of("src/test"));
            Map<String, Set<String>> byComponent = new LinkedHashMap<>();
            Set<String> impacted = new LinkedHashSet<>();
            Set<String> protectedPaths = new LinkedHashSet<>();
            for (Path f : mainFiles) {
                String rel = Workspace.rel(ws, f);
                String simple = f.getFileName().toString().replaceFirst("\\.[^.]+$", "");
                for (Components c : components) {
                    if (c.matchesPath(rel)) {
                        byComponent.computeIfAbsent(c.label(), k -> new LinkedHashSet<>()).add(rel);
                        impacted.add(rel);
                        if (c.isProtected()) {
                            protectedPaths.add(rel);
                        }
                    }
                }
                if (named.contains(simple)) {
                    impacted.add(rel);
                    byComponent.computeIfAbsent("named-in-requirement", k -> new LinkedHashSet<>()).add(rel);
                    if (Components.DB_MIGRATION.matchesPath(rel) || Components.SECURITY.matchesPath(rel)) {
                        protectedPaths.add(rel);
                    }
                }
            }
            Set<String> simpleNames = impacted.stream()
                    .map(p -> p.substring(p.lastIndexOf('/') + 1).replaceFirst("\\.[^.]+$", ""))
                    .collect(Collectors.toSet());
            List<String> tests = testFiles.stream().map(f -> Workspace.rel(ws, f))
                    .filter(rel -> simpleNames.stream().anyMatch(s -> rel.contains(s + "Test") || rel.contains(s + "IT")
                            || rel.contains(s.replace("Controller", "") + "ApiIT")))
                    .toList();
            StringBuilder md = new StringBuilder("# Impact analysis\n\n");
            byComponent.forEach((c, files) -> {
                md.append("## ").append(c).append("\n\n");
                files.forEach(f -> md.append("- `").append(f).append("`").append(protectedPaths.contains(f) ? " **(protected)**" : "").append('\n'));
                md.append('\n');
            });
            md.append("## Tests to extend\n\n");
            tests.forEach(t -> md.append("- `").append(t).append("`\n"));
            md.append("\n## Explicitly not impacted\n\n");
            if (!components.contains(Components.REDIRECT) && !components.contains(Components.CACHE)) {
                md.append("- Redirect hot path (`RedirectController`, `LinkCache`) - keep it that way\n");
            }
            Path f = Workspace.write(ctx.stageDir().resolve("impact.md"), md.toString());
            AgentOutput out = AgentOutput.of(impacted.size() + " files, " + protectedPaths.size() + " protected, " + tests.size() + " tests")
                    .put("impact.files", impacted.isEmpty() ? "(none identified - new component)" : String.join("\n", impacted))
                    .put("impact.protected", String.join("\n", protectedPaths))
                    .put("impact.tests", String.join("\n", tests))
                    .put("impact.report", f.toString())
                    .artifact(f)
                    .decide("Impact limited to components " + components.stream().map(Components::label).toList(),
                            "Derived from requirement vocabulary mapped onto the package layout", "requirements.criteria");
            if (!protectedPaths.isEmpty()) {
                out.decide("Change-control approval will be required before implementation",
                        protectedPaths.size() + " protected file(s) in scope", "requirements.criteria");
            }
            return out;
        }
    }

    // ------------------------------------------------------------------ design

    /** Synchronises the parallel analysis branches into one reviewable design note. */
    public static final class DesignSynthesis implements Agent {
        @Override
        public String name() {
            return "design-author";
        }

        @Override
        public AgentOutput run(StageContext ctx) {
            String title = ctx.read("requirements.title");
            List<String> comps = List.of(ctx.read("decompose.components", "").split(","));
            StringBuilder d = new StringBuilder("# Design note: ").append(title).append("\n\n");
            d.append("## Acceptance criteria\n\n");
            lines(ctx.read("requirements.criteria")).forEach(c -> d.append("- ").append(c).append('\n'));
            d.append("\n## Assumptions carried into design\n\n");
            lines(ctx.read("requirements.assumptions")).forEach(c -> d.append("- ").append(c).append('\n'));
            d.append("\n## Task plan\n\n").append(ctx.read("decompose.tasks")).append('\n');
            d.append("## Impacted files\n\n");
            lines(ctx.read("impact.files")).forEach(c -> d.append("- `").append(c).append("`\n"));
            d.append("\n## Risks\n\n| Component | Risk |\n|---|---|\n");
            for (String c : comps) {
                for (Components k : Components.values()) {
                    if (k.label().equals(c.trim())) {
                        d.append("| ").append(k.label()).append(" | ").append(k.risk()).append(" |\n");
                    }
                }
            }
            d.append("\n## Rollout\n\n");
            if (comps.contains("db-migration")) {
                d.append("- Expand → migrate → contract. New columns nullable with no default; backfill before enforcing.\n");
            }
            if (comps.contains("security")) {
                d.append("- Gate behind `AUTH_MODE`; ship OPTIONAL first, REQUIRED only after backfill.\n");
            }
            d.append("- Every stage is reversible: implementation is snapshotted and rolled back on a failed quality gate.\n");
            String open = ctx.read("requirements.ambiguities");
            if (open != null && !open.isBlank()) {
                d.append("\n## Open questions (design proceeds on stated assumptions)\n\n");
                lines(open).forEach(o -> d.append("- ").append(o).append('\n'));
            }
            Path f = Workspace.write(ctx.stageDir().resolve("design.md"), d.toString());
            return AgentOutput.of("design note covering " + comps.size() + " components")
                    .put("design.doc", f.toString())
                    .artifact(f)
                    .decide("Design synthesised from requirements, task plan and impact analysis",
                            "Joins both analysis branches so reviewers approve one coherent artefact",
                            "requirements.criteria", "decompose.tasks", "impact.files");
        }
    }

    // ------------------------------------------------------------------ security review (dynamic)

    /** Inserted by re-planning when protected components are in scope. */
    public static final class SecurityReview implements Agent {
        private static final Pattern DESTRUCTIVE = Pattern.compile(
                "(?i)\\b(DROP\\s+(TABLE|COLUMN)|RENAME\\s+(COLUMN|TO)|ALTER\\s+COLUMN\\s+\\w+\\s+SET\\s+NOT\\s+NULL|TRUNCATE)\\b");
        private static final Pattern NOT_NULL_ADD = Pattern.compile("(?i)ADD\\s+COLUMN\\s+\\w+\\s+[^;]*NOT\\s+NULL(?![^;]*DEFAULT)");

        @Override
        public String name() {
            return "security-reviewer";
        }

        @Override
        public AgentOutput run(StageContext ctx) {
            List<String> findings = new ArrayList<>();
            for (Path mig : Workspace.files(ctx.workspace(), List.of("src/main/resources/db/migration"))) {
                String sql = Workspace.read(mig).replaceAll("--[^\\n]*", "");
                if (DESTRUCTIVE.matcher(sql).find()) {
                    findings.add("Destructive DDL in " + mig.getFileName() + " - breaks expand/contract");
                }
                if (NOT_NULL_ADD.matcher(sql).find()) {
                    findings.add("NOT NULL column without default in " + mig.getFileName() + " - table rewrite / failed deploy");
                }
            }
            List<String> checklist = new ArrayList<>(List.of(
                    "Authorisation decisions remain in AuthorizationPolicy (single pure function)",
                    "Truth-table test enumerates every (mode × owner × caller) combination",
                    "Redirect path stays unauthenticated and free of credential lookups",
                    "No credential material logged or returned after issuance",
                    "Migrations are additive; destructive steps deferred to a contract phase"));
            StringBuilder md = new StringBuilder("# Security review\n\n## Protected files in scope\n\n");
            lines(ctx.read("impact.protected")).forEach(p -> md.append("- `").append(p).append("`\n"));
            md.append("\n## Automated findings\n\n");
            if (findings.isEmpty()) {
                md.append("- none\n");
            }
            findings.forEach(x -> md.append("- ").append(x).append('\n'));
            md.append("\n## Reviewer checklist\n\n");
            checklist.forEach(c -> md.append("- [ ] ").append(c).append('\n'));
            Path f = Workspace.write(ctx.stageDir().resolve("security-review.md"), md.toString());
            AgentOutput out = AgentOutput.of(findings.size() + " automated findings; checklist of " + checklist.size())
                    .put("security-review.findings", String.join("\n", findings))
                    .put("security-review.report", f.toString())
                    .artifact(f)
                    .decide("Migrations scanned for destructive or locking DDL", findings.isEmpty() ? "none found" : findings.size() + " found",
                            "impact.protected");
            if (!findings.isEmpty()) {
                out.escalate("security review found " + findings.size() + " issue(s) in migrations");
            }
            return out;
        }
    }

    // ------------------------------------------------------------------ helpers

    static Map<String, List<String>> sections(String text) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        String current = "";
        for (String line : text.split("\\R")) {
            if (line.startsWith("## ")) {
                current = line.substring(3).trim().toLowerCase(Locale.ROOT);
                continue;
            }
            if (line.startsWith("# ")) {
                continue;
            }
            out.computeIfAbsent(current, k -> new ArrayList<>()).add(line);
        }
        return out;
    }

    static List<String> section(Map<String, List<String>> sections, String contains) {
        return sections.entrySet().stream().filter(e -> e.getKey().contains(contains))
                .flatMap(e -> e.getValue().stream()).toList();
    }

    static List<String> bullets(List<String> lines) {
        return lines.stream().map(String::trim)
                .filter(l -> l.matches("^([-*]|\\d+[.)])\\s+.+"))
                .map(l -> l.replaceFirst("^([-*]|\\d+[.)])\\s+", "").trim())
                .toList();
    }

    static List<String> lines(String s) {
        if (s == null || s.isBlank()) {
            return List.of();
        }
        return s.lines().filter(l -> !l.isBlank()).toList();
    }

    private static String abbreviate(String s) {
        return s.length() <= 80 ? s : s.substring(0, 77) + "...";
    }
}
