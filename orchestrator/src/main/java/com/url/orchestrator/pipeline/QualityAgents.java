package com.url.orchestrator.pipeline;

import com.url.orchestrator.core.Agent;
import com.url.orchestrator.core.AgentOutput;
import com.url.orchestrator.core.Model.NonRetryableException;
import com.url.orchestrator.core.Model.StageStatus;
import com.url.orchestrator.core.StageContext;
import com.url.orchestrator.governance.Policies;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Agents for testing, static checks, documentation and release readiness. */
public final class QualityAgents {

    private QualityAgents() {
    }

    // ------------------------------------------------------------------ external tools

    /**
     * Runs a build tool. A missing tool is non-retryable (retrying cannot install Maven);
     * a non-zero exit is retryable, which absorbs genuinely flaky tests within the bound.
     */
    public static final class ShellAgent implements Agent {
        private final String name;
        private final List<String> command;
        private final List<String> requiredTools;
        private final Duration timeout;

        public ShellAgent(String name, List<String> command, List<String> requiredTools, Duration timeout) {
            this.name = name;
            this.command = List.copyOf(command);
            this.requiredTools = List.copyOf(requiredTools);
            this.timeout = timeout;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public AgentOutput run(StageContext ctx) throws Exception {
            String tree = ctx.read("implement.tree");
            for (String tool : requiredTools) {
                if (Workspace.findOnPath(tool).isEmpty()) {
                    throw new NonRetryableException("required tool '" + tool + "' is not on PATH");
                }
            }
            Path exe = Workspace.findOnPath(command.get(0))
                    .orElseThrow(() -> new NonRetryableException("'" + command.get(0) + "' is not on PATH"));
            List<String> cmd = new ArrayList<>();
            String exeName = exe.getFileName().toString().toLowerCase();
            if (Workspace.isWindows() && (exeName.endsWith(".cmd") || exeName.endsWith(".bat"))) {
                cmd.add("cmd");
                cmd.add("/c");
            }
            cmd.add(exe.toString());
            cmd.addAll(command.subList(1, command.size()));
            Path logFile = ctx.stageDir().resolve(name + "-attempt" + ctx.attempt() + ".log");
            ctx.log("running " + String.join(" ", command));
            Process p = new ProcessBuilder(cmd).directory(ctx.workspace().toFile())
                    .redirectErrorStream(true).redirectOutput(logFile.toFile()).start();
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                throw new Exception("timed out after " + timeout);
            }
            if (p.exitValue() != 0) {
                throw new Exception("exit code " + p.exitValue() + "; see " + logFile.getFileName() + ": " + tail(logFile));
            }
            return AgentOutput.of(String.join(" ", command) + " passed")
                    .put(ctx.stage().id() + ".result", "passed: " + String.join(" ", command))
                    .put(ctx.stage().id() + ".tested-tree", tree == null ? "" : tree)
                    .artifact(logFile);
        }

        private static String tail(Path log) {
            List<String> lines = Workspace.read(log).lines().filter(l -> l.contains("ERROR") || l.contains("FAIL")).toList();
            return lines.isEmpty() ? "(no ERROR lines)" : lines.subList(Math.max(0, lines.size() - 3), lines.size()).toString();
        }
    }

    /**
     * Fallback for unit tests when Maven is unavailable: the dependency-free harness in
     * {@code tools/verify} exercises the algorithmic cores. Strictly weaker than the suite, so
     * its result is degraded and needs a human waiver.
     */
    public static final class VerificationHarnessAgent implements Agent {
        private static final Pattern RESULT = Pattern.compile("passed=(\\d+) failed=(\\d+)");

        @Override
        public String name() {
            return "verification-harness";
        }

        @Override
        public AgentOutput run(StageContext ctx) throws Exception {
            Path src = ctx.workspace().resolve("tools/verify/Harness.java");
            if (!Files.exists(src)) {
                throw new NonRetryableException("tools/verify/Harness.java not found");
            }
            Path javaHome = Path.of(System.getProperty("java.home"));
            Path javac = javaHome.resolve("bin").resolve(Workspace.isWindows() ? "javac.exe" : "javac");
            Path java = javaHome.resolve("bin").resolve(Workspace.isWindows() ? "java.exe" : "java");
            Path classes = ctx.stageDir().resolve("harness-classes");
            Files.createDirectories(classes);
            Path log = ctx.stageDir().resolve("harness.log");
            int rc = new ProcessBuilder(javac.toString(), "-d", classes.toString(), src.toString())
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start().waitFor();
            if (rc != 0) {
                throw new NonRetryableException("harness does not compile on Java " + Runtime.version().feature()
                        + " (it needs the project JDK): " + Workspace.read(log).lines().filter(l -> l.contains("error")).findFirst().orElse(""));
            }
            Path runLog = ctx.stageDir().resolve("harness-run.log");
            Process p = new ProcessBuilder(java.toString(), "-cp", classes.toString(), "Harness")
                    .redirectErrorStream(true).redirectOutput(runLog.toFile()).start();
            p.waitFor(5, TimeUnit.MINUTES);
            Matcher m = RESULT.matcher(Workspace.read(runLog));
            if (!m.find() || !"0".equals(m.group(2))) {
                throw new Exception("harness reported failures: " + (m.find() ? m.group() : "no result line"));
            }
            return AgentOutput.of("harness: " + m.group())
                    .put(ctx.stage().id() + ".result", "harness only: " + m.group() + " (logic verified, wiring not)")
                    .degraded()
                    .artifact(runLog);
        }
    }

    /**
     * Last-resort fallback: defer a gate to CI. Only allowed if the CI workflow really runs the
     * deferred command - otherwise "deferred" would mean "skipped". Always degraded.
     */
    public static final class DeferToCiAgent implements Agent {
        private final String requiredCommand;

        public DeferToCiAgent(String requiredCommand) {
            this.requiredCommand = requiredCommand;
        }

        @Override
        public String name() {
            return "defer-to-ci";
        }

        @Override
        public AgentOutput run(StageContext ctx) throws Exception {
            Path workflow = ctx.workspace().resolve(".github/workflows/ci.yml");
            if (!Files.exists(workflow)) {
                throw new NonRetryableException("cannot defer: .github/workflows/ci.yml does not exist");
            }
            if (!Workspace.read(workflow).contains(requiredCommand)) {
                throw new NonRetryableException("cannot defer: CI workflow does not run '" + requiredCommand + "'");
            }
            return AgentOutput.of("deferred to CI: '" + requiredCommand + "' must pass before merge")
                    .put(ctx.stage().id() + ".result", "DEFERRED to CI (" + requiredCommand + ")")
                    .degraded()
                    .decide("Gate deferred to CI rather than skipped", "CI workflow verified to run '" + requiredCommand + "'");
        }
    }

    // ------------------------------------------------------------------ static analysis

    /**
     * Repository hygiene that no compiler checks: committed credentials, and configuration
     * that silently refers to code that does not exist (a logger level for a package that is
     * not there is a no-op that nobody notices until they need the logs).
     */
    public static final class StaticAnalysisAgent implements Agent {
        private static final Pattern LOG_LEVEL = Pattern.compile("^\\s{4}([a-z][a-z0-9_]*(?:\\.[a-z0-9_]+)+):\\s*(TRACE|DEBUG|INFO|WARN|ERROR|OFF)\\s*$");

        @Override
        public String name() {
            return "static-analyser";
        }

        @Override
        public AgentOutput run(StageContext ctx) throws Exception {
            String tree = ctx.read("implement.tree");
            List<String> findings = new ArrayList<>();
            int scanned = 0;
            for (Path f : Workspace.files(ctx.workspace(), Workspace.SOURCE_ROOTS)) {
                if (Files.size(f) > 1_000_000 || isBinary(f)) {
                    continue;
                }
                scanned++;
                String hit = Policies.SecretLeakPolicy.firstHit(Workspace.read(f));
                if (hit != null) {
                    findings.add("secret: " + Workspace.rel(ctx.workspace(), f) + " - " + hit);
                }
            }
            Path yml = ctx.workspace().resolve("src/main/resources/application.yml");
            if (Files.exists(yml)) {
                Set<String> packages = javaPackages(ctx.workspace());
                boolean inLevel = false;
                for (String line : Workspace.read(yml).split("\\R")) {
                    if (line.matches("^\\s{2}level:\\s*$")) {
                        inLevel = true;
                        continue;
                    }
                    if (inLevel && !line.startsWith("    ")) {
                        inLevel = false;
                    }
                    Matcher m = inLevel ? LOG_LEVEL.matcher(line) : null;
                    if (m != null && m.matches() && packages.stream().noneMatch(p -> p.equals(m.group(1)) || p.startsWith(m.group(1) + "."))) {
                        findings.add("config: application.yml sets log level for '" + m.group(1)
                                + "', which matches no package in src/main/java (existing roots: "
                                + packages.stream().map(p -> p.split("\\.").length > 3 ? String.join(".", List.of(p.split("\\.")).subList(0, 3)) : p)
                                .distinct().collect(Collectors.joining(", ")) + ")");
                    }
                }
            }
            Path report = Workspace.write(ctx.stageDir().resolve("static-analysis.md"),
                    "# Static analysis\n\nScanned " + scanned + " files.\n\n"
                            + (findings.isEmpty() ? "No findings.\n" : findings.stream().map(x -> "- " + x).collect(Collectors.joining("\n")) + "\n"));
            if (!findings.isEmpty()) {
                throw new NonRetryableException(findings.size() + " finding(s): " + findings);
            }
            return AgentOutput.of("scanned " + scanned + " files, no findings")
                    .put("static-analysis.result", "clean (" + scanned + " files)")
                    .put("static-analysis.tested-tree", tree == null ? "" : tree)
                    .artifact(report);
        }

        private static boolean isBinary(Path f) {
            String n = f.getFileName().toString().toLowerCase();
            return n.endsWith(".pdf") || n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jar") || n.endsWith(".class");
        }

        static Set<String> javaPackages(Path ws) {
            Set<String> out = new LinkedHashSet<>();
            Path root = ws.resolve("src/main/java");
            for (Path f : Workspace.files(ws, List.of("src/main/java"))) {
                Path parent = root.relativize(f).getParent();
                if (parent != null) {
                    out.add(parent.toString().replace('\\', '/').replace('/', '.'));
                }
            }
            return out;
        }
    }

    // ------------------------------------------------------------------ documentation

    /** Every relative link and every referenced repository path in the docs must exist. */
    public static final class DocsConsistencyAgent implements Agent {
        private static final Pattern LINK = Pattern.compile("\\]\\(([^)\\s#]+)(#[^)]*)?\\)");
        private static final Pattern CODE_PATH = Pattern.compile("`((?:\\.?[A-Za-z0-9_-]+/)+[A-Za-z0-9_.-]+\\.(?:java|ya?ml|md|sql|xml|properties))`");

        @Override
        public String name() {
            return "docs-checker";
        }

        @Override
        public AgentOutput run(StageContext ctx) throws Exception {
            String tree = ctx.read("implement.tree");
            Path ws = ctx.workspace();
            List<Path> docs = new ArrayList<>(Workspace.files(ws, List.of("README.md", "docs", "orchestrator/README.md", "tools/verify/README.md")));
            docs.removeIf(p -> !p.toString().endsWith(".md"));
            List<String> broken = new ArrayList<>();
            int links = 0;
            for (Path doc : docs) {
                String text = Workspace.read(doc);
                Matcher m = LINK.matcher(text);
                while (m.find()) {
                    String target = m.group(1);
                    if (target.matches("^[a-z]+:.*")) {
                        continue; // http:, https:, mailto:
                    }
                    links++;
                    if (!Files.exists(doc.getParent().resolve(target).normalize())) {
                        broken.add(Workspace.rel(ws, doc) + " -> " + target);
                    }
                }
                Matcher c = CODE_PATH.matcher(text);
                while (c.find()) {
                    String target = c.group(1);
                    links++;
                    if (!Files.exists(ws.resolve(target)) && !Files.exists(doc.getParent().resolve(target))
                            && Workspace.files(ws, List.of("src")).stream().noneMatch(f -> Workspace.rel(ws, f).endsWith(target))) {
                        broken.add(Workspace.rel(ws, doc) + " -> `" + target + "`");
                    }
                }
            }
            if (!broken.isEmpty()) {
                throw new NonRetryableException(broken.size() + " broken doc reference(s): " + broken);
            }
            return AgentOutput.of(docs.size() + " documents, " + links + " references, all resolve")
                    .put("docs.result", "consistent (" + links + " references)")
                    .put("docs.tested-tree", tree == null ? "" : tree);
        }
    }

    // ------------------------------------------------------------------ release

    /**
     * Joins every quality branch and states the release position plainly: what passed, what
     * was waived and on what condition, and which tree all of it applies to. It does not
     * release anything: a human signs the report off.
     */
    public static final class ReleaseReadinessAgent implements Agent {
        private final List<String> gates;

        public ReleaseReadinessAgent(List<String> gates) {
            this.gates = List.copyOf(gates);
        }

        @Override
        public String name() {
            return "release-assessor";
        }

        @Override
        public AgentOutput run(StageContext ctx) throws Exception {
            String tree = ctx.read("implement.tree");
            StringBuilder md = new StringBuilder("# Release readiness\n\n");
            md.append("Tree under release: `").append(tree).append("`\n\n");
            md.append("| Stage | Status | Result | Tested tree matches |\n|---|---|---|---|\n");
            List<String> conditions = new ArrayList<>();
            List<String> blockers = new ArrayList<>();
            for (Map.Entry<String, StageStatus> e : new java.util.TreeMap<>(ctx.statuses()).entrySet()) {
                if (e.getKey().equals(ctx.stage().id())) {
                    continue;
                }
                StageStatus st = e.getValue();
                String result = gates.contains(e.getKey()) ? Optional.ofNullable(ctx.read(e.getKey() + ".result")).orElse("") : "";
                String tested = gates.contains(e.getKey()) ? ctx.read(e.getKey() + ".tested-tree") : null;
                boolean treeMatches = tested == null || tested.isBlank() || tested.equals(tree);
                md.append("| ").append(e.getKey()).append(" | ").append(st).append(" | ").append(result.replace("|", "\\|"))
                        .append(" | ").append(gates.contains(e.getKey()) ? (treeMatches ? "yes" : "**NO**") : "n/a").append(" |\n");
                if (st == StageStatus.WAIVED) {
                    conditions.add(e.getKey() + ": " + result);
                } else if (!st.satisfiesDependency()) {
                    blockers.add(e.getKey() + " is " + st);
                }
                if (!treeMatches) {
                    blockers.add(e.getKey() + " verified a different tree than the one being released");
                }
            }
            if (!blockers.isEmpty()) {
                throw new NonRetryableException("not releasable: " + blockers);
            }
            String decision = conditions.isEmpty() ? "READY" : "READY_WITH_CONDITIONS";
            md.append("\n**Decision: ").append(decision).append("**\n");
            if (!conditions.isEmpty()) {
                md.append("\nConditions (waived locally; must be satisfied before merge):\n\n");
                conditions.forEach(c -> md.append("- ").append(c).append('\n'));
            }
            md.append("\n## Rollback plan\n\n- Revert the change set (the implement stage snapshots every file it touches).\n")
                    .append("- Schema: migrations are additive; leave columns in place, roll application back first.\n")
                    .append("- Feature exposure is controlled by `AUTH_MODE` where ownership is involved.\n");
            Path f = Workspace.write(ctx.stageDir().resolve("release-readiness.md"), md.toString());
            return AgentOutput.of(decision + (conditions.isEmpty() ? "" : " - " + conditions.size() + " condition(s)"))
                    .put("release-readiness.decision", decision)
                    .put("release-readiness.conditions", String.join("\n", conditions))
                    .put("release-readiness.report", f.toString())
                    .artifact(f)
                    .decide("Release position: " + decision,
                            conditions.isEmpty() ? "every gate passed on the released tree" : "waived gates carried as explicit merge conditions",
                            gates.stream().map(g -> g + ".result").toArray(String[]::new));
        }
    }
}
