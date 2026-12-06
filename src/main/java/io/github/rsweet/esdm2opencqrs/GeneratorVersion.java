package io.github.rsweet.esdm2opencqrs;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Properties;
import picocli.CommandLine;

/** The generator's own version, filled in from build.gradle.kts at build time. */
public final class GeneratorVersion implements CommandLine.IVersionProvider {

    public static final String VALUE = load();

    private static String load() {
        try (InputStream in = GeneratorVersion.class.getResourceAsStream("generator.properties")) {
            if (in == null) {
                throw new IllegalStateException("generator.properties is missing from the build");
            }
            Properties properties = new Properties();
            properties.load(in);
            String version = properties.getProperty("version", "");
            if (!version.matches("\\d+\\.\\d+\\.\\d+")) {
                throw new IllegalStateException("generator.properties holds no X.Y.z version: " + version);
            }
            return version;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public String[] getVersion() {
        return new String[] {"esdm2opencqrs " + VALUE};
    }
}
