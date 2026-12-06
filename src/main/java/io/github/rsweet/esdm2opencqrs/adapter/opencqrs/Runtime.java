package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Support classes the emitted app carries verbatim, kept as templates under {@code runtime/}. */
final class Runtime {

    private Runtime() {}

    private static final Pattern ERROR_MAPPING = Pattern.compile("@ExceptionHandler\\((?:\\w+\\.)*(\\w+)\\.class\\)");

    /**
     * The subscription rule of one emitted app. A reaction treats as final exactly what the app's HTTP error
     * mapping answers for, so the set is read from the emitted handlers instead of being kept beside them.
     */
    static String failure(String basePackage, Map<String, String> files) {
        TreeSet<String> refusals = new TreeSet<>();
        files.forEach((path, code) -> {
            if (path.endsWith("ExceptionHandler.java")) {
                Matcher mapped = ERROR_MAPPING.matcher(code);
                while (mapped.find()) {
                    refusals.add(mapped.group(1));
                }
            }
        });
        if (refusals.isEmpty()) {
            throw new IllegalStateException("the app maps no exception to an HTTP answer");
        }
        return source("Failure", basePackage)
                .replace("{{refusals}}", "\"" + String.join("\", \"", refusals) + "\"");
    }

    static String source(String name, String basePackage) {
        try (InputStream in = Runtime.class.getResourceAsStream("/runtime/" + name + ".java.tmpl")) {
            if (in == null) {
                throw new IllegalStateException("missing runtime template " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("{{pkg}}", basePackage);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
