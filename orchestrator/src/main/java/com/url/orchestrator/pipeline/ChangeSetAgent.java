package com.url.orchestrator.pipeline;

import com.url.orchestrator.core.Agent;
import com.url.orchestrator.core.AgentOutput;
import com.url.orchestrator.core.Model.NonRetryableException;
import com.url.orchestrator.core.StageContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/**
 * The implementation step. Applies a change set - a directory mirroring the repository
 * layout, typically produced by a coding agent - onto the workspace, snapshotting every file
 * it overwrites so the change can be compensated if a later quality gate fails.
 *
 * <p>Without a change set the implementation is assumed to have been made in the working
 * tree already (by a human or an IDE agent); the stage then only records the tree hash that
 * the downstream gates will be testing, so a later edit to the code invalidates them.
 */
public final class ChangeSetAgent implements Agent, Agent.Rollback {

    static final String MANIFEST = "applied.txt";
    static final String BACKUP = "backup";
    static final List<String> ALLOWED_ROOTS = List.of("src/", "docs/", "README.md", "pom.xml");

    @Override
    public String name() {
        return "changeset-applier";
    }

    @Override
    public AgentOutput run(StageContext ctx) throws Exception {
        String changeset = ctx.read("input.changeset", "");
        ctx.read("design.doc"); // the design this implements; declared so a design change re-plans this stage
        if (changeset.isBlank()) {
            String tree = Workspace.treeHash(ctx.workspace());
            return AgentOutput.of("no change set supplied; validating working tree " + tree.substring(0, 12))
                    .put("implement.mode", "working-tree")
                    .put("implement.tree", tree)
                    .decide("Validate the working tree as-is", "No change set supplied; implementation was made directly in the workspace",
                            "input.changeset", "input.workspace-hash");
        }
        Path source = Path.of(changeset).toAbsolutePath().normalize();
        if (!Files.isDirectory(source)) {
            throw new NonRetryableException("change set directory not found: " + source);
        }
        List<Path> files = Workspace.files(source, List.of("."));
        Path backupRoot = ctx.stageDir().resolve(BACKUP);
        List<String> manifest = new ArrayList<>();
        List<Path> written = new ArrayList<>();
        for (Path f : files) {
            String rel = Workspace.rel(source, f);
            if (rel.contains("..") || ALLOWED_ROOTS.stream().noneMatch(rel::startsWith)) {
                throw new NonRetryableException("change set path outside permitted roots " + ALLOWED_ROOTS + ": " + rel);
            }
        }
        for (Path f : files) {
            String rel = Workspace.rel(source, f);
            Path target = ctx.workspace().resolve(rel).normalize();
            boolean existed = Files.exists(target);
            if (existed) {
                Path backup = backupRoot.resolve(rel);
                Files.createDirectories(backup.getParent());
                Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.createDirectories(target.getParent());
            Files.copy(f, target, StandardCopyOption.REPLACE_EXISTING);
            manifest.add((existed ? "M " : "A ") + rel);
            written.add(target);
        }
        Files.write(ctx.stageDir().resolve(MANIFEST), manifest);
        String tree = Workspace.treeHash(ctx.workspace());
        ctx.log("applied " + manifest.size() + " file(s): " + manifest);
        AgentOutput result = AgentOutput.of("applied " + manifest.size() + " file(s) from change set")
                .put("implement.mode", "changeset")
                .put("implement.files", String.join("\n", manifest))
                .put("implement.tree", tree)
                .decide("Applied change set with per-file snapshot", "Every overwritten file is backed up so a failed gate can restore it",
                        "input.changeset", "design.doc");
        written.forEach(result::artifact);
        return result;
    }

    /** Restores overwritten files and deletes added ones, from the manifest. */
    @Override
    public void rollback(StageContext ctx) throws IOException {
        Path manifest = ctx.stageDir().resolve(MANIFEST);
        if (!Files.exists(manifest)) {
            return; // working-tree mode: nothing was applied, nothing to undo
        }
        List<String> lines = Files.readAllLines(manifest);
        for (String line : lines) {
            String rel = line.substring(2);
            Path target = ctx.workspace().resolve(rel).normalize();
            if (line.startsWith("M ")) {
                Files.copy(ctx.stageDir().resolve(BACKUP).resolve(rel), target, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.deleteIfExists(target);
            }
        }
        Files.move(manifest, ctx.stageDir().resolve(MANIFEST + ".rolled-back"), StandardCopyOption.REPLACE_EXISTING);
        ctx.log("rolled back " + lines.size() + " file(s)");
    }
}
