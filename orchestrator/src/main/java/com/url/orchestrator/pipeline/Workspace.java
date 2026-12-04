package com.url.orchestrator.pipeline;

import com.url.orchestrator.observability.Hashing;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Stream;

/** File-system helpers shared by the agents. */
public final class Workspace {

    /** Paths that make up "the change under review" for this repository. */
    public static final List<String> SOURCE_ROOTS = List.of("src", "docs", "README.md", "pom.xml", "docker-compose.yml", ".github");

    private static final List<String> EXCLUDED = List.of("target", "build", "runs", ".git", "node_modules", ".idea");

    private Workspace() {
    }

    /** Every regular file under the given workspace-relative roots, sorted, build output excluded. */
    public static List<Path> files(Path workspace, List<String> roots) {
        List<Path> out = new ArrayList<>();
        for (String root : roots) {
            Path p = workspace.resolve(root);
            if (Files.isRegularFile(p)) {
                out.add(p);
            } else if (Files.isDirectory(p)) {
                try (Stream<Path> walk = Files.walk(p)) {
                    walk.filter(Files::isRegularFile)
                            .filter(f -> workspace.relativize(f).toString().replace('\\', '/').split("/").length > 0)
                            .filter(f -> EXCLUDED.stream().noneMatch(ex -> segments(workspace, f).contains(ex)))
                            .forEach(out::add);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
        out.sort(null);
        return out;
    }

    private static List<String> segments(Path workspace, Path f) {
        return List.of(workspace.relativize(f).toString().replace('\\', '/').split("/"));
    }

    /** Content hash of the source tree: changes whenever any tracked file changes. */
    public static String treeHash(Path workspace) {
        StringBuilder sb = new StringBuilder();
        for (Path f : files(workspace, SOURCE_ROOTS)) {
            sb.append(rel(workspace, f)).append('=').append(Hashing.sha256(read(f))).append('\n');
        }
        return Hashing.sha256(sb.toString());
    }

    public static String rel(Path workspace, Path f) {
        return workspace.toAbsolutePath().normalize().relativize(f.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    public static String read(Path f) {
        try {
            return new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static Path write(Path f, String content) {
        try {
            Files.createDirectories(f.getParent());
            Files.writeString(f, content, StandardCharsets.UTF_8);
            return f;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Locates an executable on PATH, honouring PATHEXT on Windows. */
    public static Optional<Path> findOnPath(String exe) {
        String path = System.getenv("PATH");
        if (path == null) {
            return Optional.empty();
        }
        List<String> exts = new ArrayList<>(List.of(""));
        if (isWindows()) {
            String pathext = System.getenv().getOrDefault("PATHEXT", ".EXE;.BAT;.CMD");
            for (String e : pathext.split(";")) {
                exts.add(e.toLowerCase(Locale.ROOT));
            }
        }
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            for (String ext : exts) {
                try {
                    Path candidate = Path.of(dir.trim(), exe + ext);
                    if (Files.isRegularFile(candidate) && (isWindows() ? !ext.isEmpty() : Files.isExecutable(candidate))) {
                        return Optional.of(candidate);
                    }
                } catch (RuntimeException ignored) {
                    // malformed PATH entry
                }
            }
        }
        return Optional.empty();
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
