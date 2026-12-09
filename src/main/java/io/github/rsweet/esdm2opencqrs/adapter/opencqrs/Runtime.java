package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/** Support classes the emitted app carries verbatim, kept as templates under {@code runtime/}. */
final class Runtime {

    private Runtime() {}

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
