package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import tools.jackson.databind.json.JsonMapper;

/** The shared vectors and example models of the family, read where they are kept. */
final class Family {

    static final JsonMapper JSON = JsonMapper.builder().build();

    static final Path HOME = Path.of(System.getenv().getOrDefault("ESDM_EXTENSIONS", "../esdm-extensions"));
    static final Path VECTORS = HOME.resolve("blueprint/vectors");

    /** The names the test catalog gives the example apps. */
    private static final Map<String, String> FOLDERS = Map.of(
            "trials", "0006-process-manager",
            "users", "0007-dynamic-consistency-boundary",
            "directory", "0008-query-parameters",
            "search", "0009-search-index",
            "external-systems", "0010-external-systems");

    private Family() {}

    /** The folder with the {@code model} of an app: the family's own example, else the one of this repository. */
    static Path example(String name) {
        return example(name, "model");
    }

    static Path example(String name, String models) {
        Path shared = HOME.resolve("examples").resolve(FOLDERS.getOrDefault(name, name));
        Path own = Path.of("examples").resolve(name);
        Path found = Files.isDirectory(shared.resolve(models)) ? shared : own;
        if (!Files.isDirectory(found.resolve(models))) {
            throw new IllegalStateException("no example " + name + " in " + shared + " or " + own);
        }
        return found;
    }

    static List<Path> vectorFiles() {
        try (Stream<Path> files = Files.list(VECTORS)) {
            return files.filter(file -> file.toString().endsWith(".json")).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> vector(String suite) {
        try {
            return JSON.readValue(Files.readString(VECTORS.resolve(suite + ".json")), Map.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
