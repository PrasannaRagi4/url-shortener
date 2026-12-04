package com.url.orchestrator.governance;

import com.url.orchestrator.core.AgentOutput;
import com.url.orchestrator.core.Model.Phase;
import com.url.orchestrator.core.Model.Risk;
import com.url.orchestrator.core.Stage;
import com.url.orchestrator.core.StageContext;
import com.url.orchestrator.observability.AuditLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The default guardrails: one per category the assignment calls out. */
public final class Policies {

    private Policies() {
    }

    public static List<Policy> defaults() {
        return List.of(new SecretLeakPolicy(), new ChangeControlPolicy(), new CompliancePolicy());
    }

    /**
     * SECURITY. Blocks any stage whose output or declared artifacts contain credential
     * material. Runs after execution, so a block also triggers that stage's rollback.
     */
    public static final class SecretLeakPolicy implements Policy {

        static final List<Pattern> PATTERNS = List.of(
                Pattern.compile("AKIA[0-9A-Z]{16}"),                                   // AWS access key id
                Pattern.compile("-----BEGIN (RSA |EC |OPENSSH )?PRIVATE KEY-----"),
                Pattern.compile("\\bsk_(live|test)?_?[A-Za-z0-9]{32,}\\b"),            // API keys incl. this service's
                Pattern.compile("(?i)\\b(password|passwd|secret|token)\\s*[:=]\\s*['\"][^'\"\\s]{8,}['\"]"),
                Pattern.compile("ghp_[A-Za-z0-9]{36}"));                               // GitHub token

        @Override
        public String name() {
            return "secret-leak";
        }

        @Override
        public Category category() {
            return Category.SECURITY;
        }

        @Override
        public Result evaluate(Checkpoint cp, Stage stage, StageContext ctx, AgentOutput out) {
            if (cp != Checkpoint.POST_EXECUTION || out == null) {
                return Result.allow();
            }
            for (Map.Entry<String, String> e : out.values().entrySet()) {
                String hit = firstHit(e.getValue());
                if (hit != null) {
                    return Result.block("credential-like value in output '" + e.getKey() + "' (" + hit + ")");
                }
            }
            for (Path artifact : out.artifacts()) {
                if (!Files.isRegularFile(artifact)) {
                    continue;
                }
                try {
                    if (Files.size(artifact) > 2_000_000) {
                        continue;
                    }
                    String hit = firstHit(new String(Files.readAllBytes(artifact), StandardCharsets.UTF_8));
                    if (hit != null) {
                        return Result.block("credential-like content in artifact " + artifact.getFileName() + " (" + hit + ")");
                    }
                } catch (IOException ex) {
                    return Result.block("could not scan artifact " + artifact + ": " + ex.getMessage());
                }
            }
            return Result.allow();
        }

        /** @return a redacted description of the first match, never the secret itself */
        public static String firstHit(String text) {
            if (text == null) {
                return null;
            }
            for (Pattern p : PATTERNS) {
                Matcher m = p.matcher(text);
                if (m.find()) {
                    String s = m.group();
                    return "pattern " + p.pattern().substring(0, Math.min(18, p.pattern().length()))
                            + "... matched '" + s.substring(0, Math.min(4, s.length())) + "****'";
                }
            }
            return null;
        }
    }

    /**
     * CHANGE CONTROL. High-impact actions need a human before they run: any HIGH-risk stage,
     * any stage that declares a pre-approval checkpoint, and any implementation stage once
     * impact analysis has flagged protected paths (migrations, security code).
     */
    public static final class ChangeControlPolicy implements Policy {
        @Override
        public String name() {
            return "change-control";
        }

        @Override
        public Category category() {
            return Category.CHANGE_CONTROL;
        }

        @Override
        public Result evaluate(Checkpoint cp, Stage stage, StageContext ctx, AgentOutput out) {
            if (cp != Checkpoint.PRE_EXECUTION) {
                return Result.allow();
            }
            if (stage.risk() == Risk.HIGH) {
                return Result.approval("HIGH-risk stage requires approval before execution");
            }
            if (stage.phase() == Phase.IMPLEMENTATION && stage.reads().contains("impact.protected")) {
                String protectedPaths = ctx.read("impact.protected");
                if (protectedPaths != null && !protectedPaths.isBlank()) {
                    return Result.approval("change touches protected paths: " + protectedPaths.replace('\n', ' ').trim());
                }
            }
            return Result.allow();
        }
    }

    /**
     * COMPLIANCE. (1) The audit trail must be intact before any non-LOW-risk stage runs - work
     * proceeding on a tampered record is not auditable. (2) Agents may write only inside their
     * stage directory or the workspace prefixes their stage declares: the autonomy boundary.
     */
    public static final class CompliancePolicy implements Policy {
        @Override
        public String name() {
            return "compliance";
        }

        @Override
        public Category category() {
            return Category.COMPLIANCE;
        }

        @Override
        public Result evaluate(Checkpoint cp, Stage stage, StageContext ctx, AgentOutput out) {
            if (cp == Checkpoint.PRE_EXECUTION) {
                if (stage.risk() == Risk.LOW) {
                    return Result.allow();
                }
                AuditLog.Verification v = AuditLog.verify(ctx.runDir().resolve(AuditLog.FILE_NAME));
                return v.intact() ? Result.allow() : Result.block("audit trail integrity check failed: " + v.detail());
            }
            List<String> violations = new ArrayList<>();
            Path stageDir = ctx.stageDir().toAbsolutePath().normalize();
            for (Path artifact : out.artifacts()) {
                if (artifact.startsWith(stageDir)) {
                    continue;
                }
                boolean allowed = stage.writeScope().stream()
                        .map(prefix -> ctx.workspace().resolve(prefix).toAbsolutePath().normalize())
                        .anyMatch(artifact::startsWith);
                if (!allowed) {
                    violations.add(artifact.toString());
                }
            }
            return violations.isEmpty()
                    ? Result.allow()
                    : Result.block("wrote outside its declared scope: " + String.join(", ", violations));
        }
    }
}
