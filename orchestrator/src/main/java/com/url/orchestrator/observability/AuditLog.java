package com.url.orchestrator.observability;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Append-only, hash-chained audit trail (JSON Lines). Each record carries the hash of the
 * previous one, so deleting, reordering or editing any line breaks the chain from that
 * point on and {@link #verify} reports where. It survives resumes: reopening continues the
 * existing chain rather than starting a new one.
 *
 * <p>Tamper-evident, not tamper-proof: someone who can rewrite the whole file can rebuild
 * the chain. Anchoring the head hash externally (a CI artifact, a ticket) closes that gap.
 */
public final class AuditLog {

    public static final String FILE_NAME = "audit.jsonl";
    private static final String GENESIS = "0".repeat(64);
    private static final Pattern TAIL = Pattern.compile("^(.*),\"hash\":\"([0-9a-f]{64})\"}$");
    /** One lock for writes and verification, so a verifier never reads a half-written line. */
    private static final Object LOCK = new Object();

    private final Path file;
    private long seq;
    private String lastHash;

    private AuditLog(Path file, long seq, String lastHash) {
        this.file = file;
        this.seq = seq;
        this.lastHash = lastHash;
    }

    public static AuditLog open(Path file) {
        synchronized (LOCK) {
            try {
                Files.createDirectories(file.getParent());
                if (!Files.exists(file)) {
                    return new AuditLog(file, 0, GENESIS);
                }
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                if (lines.isEmpty()) {
                    return new AuditLog(file, 0, GENESIS);
                }
                String last = lines.get(lines.size() - 1);
                Matcher m = TAIL.matcher(last);
                if (!m.matches()) {
                    throw new IllegalStateException("audit log tail is malformed; refusing to extend it");
                }
                return new AuditLog(file, (long) Json.number(last, "seq", lines.size()), m.group(2));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    public Path file() {
        return file;
    }

    /**
     * @param actor who acted: {@code orchestrator}, an agent name, a policy, or {@code human:<id>}
     */
    public void record(String runId, String actor, String event, String stageId, Map<String, ?> details) {
        synchronized (LOCK) {
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("seq", ++seq);
            rec.put("ts", Instant.now().toString());
            rec.put("runId", runId);
            rec.put("actor", actor);
            rec.put("event", event);
            rec.put("stage", stageId == null ? "" : stageId);
            rec.put("details", details == null ? Map.of() : details);
            rec.put("prevHash", lastHash);
            String body = Json.write(rec);
            String hash = Hashing.sha256(body);
            String line = body.substring(0, body.length() - 1) + ",\"hash\":\"" + hash + "\"}" + System.lineSeparator();
            try {
                Files.writeString(file, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new UncheckedIOException("audit write failed; refusing to continue unaudited", e);
            }
            lastHash = hash;
        }
    }

    public record Verification(boolean intact, long records, String headHash, String detail) {
    }

    public static Verification verify(Path file) {
        synchronized (LOCK) {
            if (!Files.exists(file)) {
                return new Verification(true, 0, GENESIS, "no audit records yet");
            }
            List<String> lines;
            try {
                lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                return new Verification(false, 0, "", "unreadable: " + e.getMessage());
            }
            String prev = GENESIS;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                Matcher m = TAIL.matcher(line);
                if (!m.matches()) {
                    return new Verification(false, i, prev, "line " + (i + 1) + " malformed");
                }
                String body = m.group(1) + "}";
                if (!prev.equals(Json.string(line, "prevHash"))) {
                    return new Verification(false, i, prev, "line " + (i + 1) + " does not chain to its predecessor");
                }
                if (!Hashing.sha256(body).equals(m.group(2))) {
                    return new Verification(false, i, prev, "line " + (i + 1) + " content does not match its hash");
                }
                prev = m.group(2);
            }
            return new Verification(true, lines.size(), prev, "chain intact");
        }
    }
}
