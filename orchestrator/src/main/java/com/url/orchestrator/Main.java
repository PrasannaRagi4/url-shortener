package com.url.orchestrator;

import com.url.orchestrator.core.Model.RunStatus;
import com.url.orchestrator.core.Orchestrator;
import com.url.orchestrator.governance.Approvals;
import com.url.orchestrator.governance.Policies;
import com.url.orchestrator.observability.AuditLog;
import com.url.orchestrator.observability.Json;
import com.url.orchestrator.observability.RunMetrics;
import com.url.orchestrator.pipeline.UrlShortenerPipeline;
import com.url.orchestrator.pipeline.Workspace;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/** Command-line entry point. See orchestrator/README.md. */
public final class Main {

    private static final String USAGE = """
            usage: orchestrate <command> [options]

              run           --requirement <file> [--run-id <id>] [--changeset <dir>]
                            [--approvals <file> | --interactive] [--parallelism <n>] [--max-minutes <n>]
              resume        --run-id <id> [--requirement <file>] [--changeset <dir>] [--approvals <file> | --interactive]
              stop          --run-id <id>          create the kill switch; the run halts safely after in-flight stages
              status        --run-id <id>
              verify-audit  --run-id <id>
              metrics                              reliability metrics across all recorded sessions

              common:       --workspace <dir>      repository root (default: current directory)

            exit codes: 0 succeeded, 2 awaiting approval, 3 safe-stopped, 4 rolled back, 5 failed, 1 usage/error
            """;

    private Main() {
    }

    public static void main(String[] args) {
        try {
            System.exit(run(args));
        } catch (IllegalArgumentException | IllegalStateException e) {
            System.err.println("error: " + e.getMessage());
            System.exit(1);
        } catch (IOException e) {
            System.err.println("I/O error: " + e.getMessage());
            System.exit(1);
        }
    }

    static int run(String[] args) throws IOException {
        if (args.length == 0 || args[0].equals("-h") || args[0].equals("--help")) {
            System.out.print(USAGE);
            return args.length == 0 ? 1 : 0;
        }
        Map<String, String> opts = parse(args);
        Path workspace = Path.of(opts.getOrDefault("workspace", ".")).toAbsolutePath().normalize();
        Path runsRoot = workspace.resolve("orchestrator").resolve("runs");
        String command = args[0];
        switch (command) {
            case "run", "resume" -> {
                return execute(command, opts, workspace, runsRoot);
            }
            case "stop" -> {
                Path dir = runDir(runsRoot, opts);
                Files.writeString(dir.resolve(Orchestrator.STOP_FILE), "stop requested " + java.time.Instant.now() + "\n");
                System.out.println("kill switch set: " + dir.resolve(Orchestrator.STOP_FILE)
                        + "\nThe run halts after in-flight stages finish. Delete the file before resuming.");
                return 0;
            }
            case "status" -> {
                Path dir = runDir(runsRoot, opts);
                Properties p = load(dir.resolve(Orchestrator.STATE_FILE));
                System.out.println("run " + p.getProperty("run.id") + ": " + p.getProperty("run.status") + " (updated " + p.getProperty("run.updatedAt") + ")");
                p.stringPropertyNames().stream().filter(k -> k.startsWith("stage.") && k.endsWith(".status")).sorted()
                        .forEach(k -> System.out.printf("  %-20s %-12s %s%n", k.substring(6, k.length() - 7), p.getProperty(k),
                                p.getProperty(k.replace(".status", ".detail"), "")));
                return 0;
            }
            case "verify-audit" -> {
                AuditLog.Verification v = AuditLog.verify(runDir(runsRoot, opts).resolve(AuditLog.FILE_NAME));
                System.out.println((v.intact() ? "INTACT" : "BROKEN") + ": " + v.records() + " records - " + v.detail() + " - head " + v.headHash());
                return v.intact() ? 0 : 5;
            }
            case "metrics" -> {
                System.out.println(Json.write(RunMetrics.aggregate(runsRoot)));
                return 0;
            }
            default -> throw new IllegalArgumentException("unknown command '" + command + "'\n" + USAGE);
        }
    }

    private static int execute(String command, Map<String, String> opts, Path workspace, Path runsRoot) throws IOException {
        boolean resume = command.equals("resume");
        String runId = opts.getOrDefault("run-id", resume ? null
                : "run-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
        if (runId == null) {
            throw new IllegalArgumentException("resume needs --run-id");
        }
        Path dir = runsRoot.resolve(runId);
        Files.createDirectories(dir);

        // Remember how the run was invoked so a resume re-seeds the same inputs unless overridden.
        Path invocation = dir.resolve("invocation.properties");
        Properties inv = resume && Files.exists(invocation) ? load(invocation) : new Properties();
        for (String k : new String[]{"requirement", "changeset", "approvals"}) {
            if (opts.containsKey(k)) {
                inv.setProperty(k, Path.of(opts.get(k)).toAbsolutePath().normalize().toString());
            }
        }
        if (inv.getProperty("requirement") == null) {
            throw new IllegalArgumentException("--requirement <file> is required");
        }
        try (Writer w = Files.newBufferedWriter(invocation, StandardCharsets.UTF_8)) {
            inv.store(w, "orchestrator invocation");
        }

        Path requirement = Path.of(inv.getProperty("requirement"));
        if (!Files.isRegularFile(requirement)) {
            throw new IllegalArgumentException("requirement file not found: " + requirement);
        }
        Map<String, String> seeds = new HashMap<>();
        seeds.put("input.requirement", Workspace.read(requirement));
        seeds.put("input.changeset", inv.getProperty("changeset", ""));
        seeds.put("input.workspace-hash", Workspace.treeHash(workspace));

        Approvals.Gateway gateway = opts.containsKey("interactive")
                ? new Approvals.ConsoleGateway(System.getProperty("user.name", "operator"))
                : new Approvals.FileGateway(inv.getProperty("approvals") == null ? null : Path.of(inv.getProperty("approvals")));

        Orchestrator.Settings settings = new Orchestrator.Settings();
        settings.parallelism = Integer.parseInt(opts.getOrDefault("parallelism", "3"));
        settings.maxRunDuration = Duration.ofMinutes(Long.parseLong(opts.getOrDefault("max-minutes", "90")));

        Orchestrator orchestrator = new Orchestrator(new UrlShortenerPipeline(), Policies.defaults(), gateway,
                workspace, runsRoot, settings);
        Orchestrator.RunResult result = resume ? orchestrator.resume(runId, seeds) : orchestrator.start(runId, seeds);

        System.out.println();
        System.out.printf("%-20s %-12s %-8s %s%n", "STAGE", "STATUS", "ATTEMPTS", "DETAIL");
        result.stages().forEach(s -> System.out.printf("%-20s %-12s %-8d %s%n", s.id(), s.status(), s.attempts(),
                s.detail().length() > 110 ? s.detail().substring(0, 107) + "..." : s.detail()));
        System.out.println();
        System.out.println("outcome: " + result.status() + " - " + result.reason());
        if (result.status() == RunStatus.AWAITING_APPROVAL) {
            System.out.println("record the decision in " + (inv.getProperty("approvals") == null ? "an approvals file (--approvals)" : inv.getProperty("approvals"))
                    + " then: orchestrate resume --run-id " + runId);
        }
        return switch (result.status()) {
            case SUCCEEDED -> 0;
            case AWAITING_APPROVAL -> 2;
            case SAFE_STOPPED -> 3;
            case ROLLED_BACK -> 4;
            case FAILED -> 5;
        };
    }

    private static Path runDir(Path runsRoot, Map<String, String> opts) {
        String id = opts.get("run-id");
        if (id == null) {
            throw new IllegalArgumentException("--run-id is required");
        }
        Path dir = runsRoot.resolve(id);
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("no such run: " + id);
        }
        return dir;
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("--")) {
                throw new IllegalArgumentException("unexpected argument '" + a + "'");
            }
            String key = a.substring(2);
            if (key.equals("interactive")) {
                out.put(key, "true");
            } else if (i + 1 < args.length) {
                out.put(key, args[++i]);
            } else {
                throw new IllegalArgumentException("missing value for " + a);
            }
        }
        return out;
    }

    private static Properties load(Path f) throws IOException {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            p.load(r);
        }
        return p;
    }
}
