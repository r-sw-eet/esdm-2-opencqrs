package io.github.rsweet.esdm2opencqrs.adapter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/** An in-memory tree of files an adapter wants written, keyed by relative path. */
public final class GeneratedProject {

    /** The paths of the last generation, one per line. */
    private static final String LIST = ".generated-files";

    private final Map<String, String> files = new LinkedHashMap<>();

    public void add(String relativePath, String contents) {
        files.put(relativePath.replaceAll("^/+", ""), contents);
    }

    public Map<String, String> files() {
        return Collections.unmodifiableMap(files);
    }

    /** Writes the files, and removes those of the last generation that this one no longer has. */
    public void writeTo(Path directory) throws IOException {
        Path root = directory.toAbsolutePath().normalize();
        Path list = root.resolve(LIST);
        if (Files.isRegularFile(list)) {
            for (String path : Files.readAllLines(list)) {
                Path old = root.resolve(path).normalize();
                if (!path.isBlank() && !files.containsKey(path) && old.startsWith(root) && Files.isRegularFile(old)) {
                    Files.delete(old);
                    removeEmpty(old.getParent(), root);
                }
            }
        }
        for (Map.Entry<String, String> entry : files.entrySet()) {
            Path target = root.resolve(entry.getKey());
            Files.createDirectories(target.getParent());
            Files.writeString(target, entry.getValue(), StandardCharsets.UTF_8);
        }
        Files.createDirectories(root);
        Files.writeString(list, String.join("\n", files.keySet().stream().sorted().toList()) + "\n", StandardCharsets.UTF_8);
    }

    private static void removeEmpty(Path folder, Path root) throws IOException {
        for (Path at = folder; !at.equals(root); at = at.getParent()) {
            try (Stream<Path> left = Files.list(at)) {
                if (left.findAny().isPresent()) {
                    return;
                }
            }
            Files.delete(at);
        }
    }
}
