package com.url.orchestrator.governance;

import com.url.orchestrator.core.Model.Risk;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/** Human approval checkpoints. Agents can request approval; only a human can grant it. */
public final class Approvals {

    private Approvals() {
    }

    public enum Kind {
        /** Before a high-impact action runs. Key: {@code <stage>}. */
        PRE_EXECUTION(""),
        /** Sign-off on an output (escalations, assumptions). Key: {@code <stage>.signoff}. */
        SIGNOFF(".signoff"),
        /** Accepting a degraded fallback result instead of the real one. Key: {@code <stage>.waiver}. */
        WAIVER(".waiver");

        private final String suffix;

        Kind(String suffix) {
            this.suffix = suffix;
        }

        public String key(String stageId) {
            return stageId + suffix;
        }
    }

    public enum Outcome { APPROVED, REJECTED, PENDING }

    public record Request(String runId, String stageId, Kind kind, Risk risk, List<String> reasons, String summary) {
        public String key() {
            return kind.key(stageId);
        }
    }

    public record Decision(Outcome outcome, String approver, String comment) {
        public static Decision pending() {
            return new Decision(Outcome.PENDING, "", "no decision recorded");
        }
    }

    public interface Gateway {
        Decision request(Request request);
    }

    /**
     * Reads decisions from a properties file that a human edits, then the run is resumed.
     * Re-read on every request so an approval recorded mid-run is honoured. Anything other
     * than an explicit {@code approve} is not an approval.
     *
     * <pre>
     * approver=jane.doe
     * design=approve
     * unit-tests.waiver=approve
     * unit-tests.waiver.comment=Maven unavailable locally; CI gate must pass before merge
     * release-readiness.signoff=reject
     * </pre>
     */
    public static final class FileGateway implements Gateway {
        private final Path file;

        public FileGateway(Path file) {
            this.file = file;
        }

        @Override
        public Decision request(Request request) {
            if (file == null || !Files.exists(file)) {
                return Decision.pending();
            }
            Properties p = new Properties();
            try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                p.load(r);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            String raw = p.getProperty(request.key());
            String approver = p.getProperty(request.key() + ".approver", p.getProperty("approver", "unknown"));
            String comment = p.getProperty(request.key() + ".comment", "");
            if (raw == null) {
                return Decision.pending();
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "approve", "approved" -> new Decision(Outcome.APPROVED, approver, comment);
                case "reject", "rejected" -> new Decision(Outcome.REJECTED, approver, comment);
                default -> Decision.pending();
            };
        }
    }

    /** Interactive approvals on the terminal. Serialised: stages run in parallel, humans do not. */
    public static final class ConsoleGateway implements Gateway {
        private final BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        private final String approver;

        public ConsoleGateway(String approver) {
            this.approver = approver;
        }

        @Override
        public synchronized Decision request(Request r) {
            System.out.println();
            System.out.println("=== APPROVAL REQUIRED: " + r.kind() + " for stage '" + r.stageId() + "' (risk " + r.risk() + ") ===");
            r.reasons().forEach(reason -> System.out.println("  - " + reason));
            if (r.summary() != null && !r.summary().isBlank()) {
                System.out.println("  output: " + r.summary());
            }
            System.out.print("Approve? [y]es / [n]o / [d]efer: ");
            System.out.flush();
            try {
                String line = in.readLine();
                if (line == null) {
                    return Decision.pending();
                }
                return switch (line.trim().toLowerCase(Locale.ROOT)) {
                    case "y", "yes" -> new Decision(Outcome.APPROVED, approver, "approved interactively");
                    case "n", "no" -> new Decision(Outcome.REJECTED, approver, "rejected interactively");
                    default -> Decision.pending();
                };
            } catch (IOException e) {
                return Decision.pending();
            }
        }
    }
}
