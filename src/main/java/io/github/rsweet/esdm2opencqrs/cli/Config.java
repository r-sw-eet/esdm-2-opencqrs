package io.github.rsweet.esdm2opencqrs.cli;

import io.github.rsweet.esdm2opencqrs.model.Findings;
import io.github.rsweet.esdm2opencqrs.model.Raw;
import io.github.rsweet.esdm2opencqrs.model.Yamls;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The {@code esdmgen.yaml} of an app; without the file the options of the command carry the configuration. */
final class Config {

    /** Every key the family knows, by the mapping that holds it; an option of another generator is not unknown. */
    private static final Map<String, List<String>> KNOWN = Map.of(
            "", List.of("target", "model", "out", "wiring", "lint", "options"),
            "lint", List.of("strict"),
            "options", List.of("appName", "source", "namespace", "basePackage", "rules", "reactions"),
            "options.rules", List.of("lang"));

    private Config() {}

    static Map<String, Object> read(Path file, Findings findings) throws IOException {
        if (!Files.exists(file)) {
            return new LinkedHashMap<>();
        }
        Map<String, Object> config;
        try {
            config = Yamls.mapping(Files.readString(file), "esdmgen.yaml");
        } catch (RuntimeException broken) {
            findings.error("core: " + broken.getMessage());
            return new LinkedHashMap<>();
        }
        check("", config, findings);
        return config;
    }

    private static void check(String path, Object value, Findings findings) {
        if (!(value instanceof Map<?, ?>)) {
            if (value != null) {
                findings.error("core: esdmgen.yaml: `" + path + "` is not a mapping");
            }
            return;
        }
        Raw.record(value).forEach((key, inner) -> {
            String at = path.isEmpty() ? key : path + "." + key;
            if (!KNOWN.get(path).contains(key)) {
                findings.warn("core: esdmgen.yaml: nothing reads the key `" + at + "`");
            } else if (KNOWN.containsKey(at)) {
                check(at, inner, findings);
            }
        });
    }
}
