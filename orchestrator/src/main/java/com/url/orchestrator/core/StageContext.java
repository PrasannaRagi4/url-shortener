package com.url.orchestrator.core;

import com.url.orchestrator.core.Model.StageStatus;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Collections;
import java.util.Map;

/**
 * Everything an agent may see. Reads are restricted to the keys its stage declared: an agent
 * that silently depends on undeclared context would defeat change detection and re-planning,
 * so the boundary is enforced rather than documented.
 */
public final class StageContext {

    private final String runId;
    private final Stage stage;
    private final Blackboard board;
    private final Path workspace;
    private final Path runDir;
    private final int attempt;
    private final Map<String, StageStatus> statuses;

    public StageContext(String runId, Stage stage, Blackboard board, Path workspace, Path runDir,
                        int attempt, Map<String, StageStatus> statuses) {
        this.runId = runId;
        this.stage = stage;
        this.board = board;
        this.workspace = workspace;
        this.runDir = runDir;
        this.attempt = attempt;
        this.statuses = statuses;
    }

    public StageContext withAttempt(int nextAttempt) {
        return new StageContext(runId, stage, board, workspace, runDir, nextAttempt, statuses);
    }

    public String read(String key) {
        if (!stage.reads().contains(key) && !key.startsWith(stage.id() + ".")) {
            throw new IllegalStateException("Autonomy boundary: stage '" + stage.id()
                    + "' read undeclared context key '" + key + "'");
        }
        return board.value(key);
    }

    public String read(String key, String fallback) {
        String v = read(key);
        return v == null || v.isEmpty() ? fallback : v;
    }

    public Blackboard.Entry entry(String key) {
        read(key); // enforce the boundary
        return board.get(key);
    }

    public String runId() {
        return runId;
    }

    public Stage stage() {
        return stage;
    }

    public int attempt() {
        return attempt;
    }

    public Path workspace() {
        return workspace;
    }

    public Path runDir() {
        return runDir;
    }

    /** Read-only view of every stage's status. Used by release-readiness style agents. */
    public Map<String, StageStatus> statuses() {
        return Collections.unmodifiableMap(statuses);
    }

    public Path stageDir() {
        Path dir = runDir.resolve("stages").resolve(stage.id());
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return dir;
    }

    public void log(String message) {
        String line = Instant.now() + " [" + stage.id() + "#" + attempt + "] " + message + System.lineSeparator();
        try {
            Files.writeString(stageDir().resolve("agent.log"), line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
