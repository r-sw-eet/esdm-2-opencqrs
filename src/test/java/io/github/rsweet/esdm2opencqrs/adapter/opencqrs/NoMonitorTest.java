package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The emitted apps run on JDK 21 with two CPUs, so two carrier threads: a virtual thread that waits inside a monitor
 * keeps its carrier, and two of them stop every other virtual thread, the ones they wait for included.
 */
class NoMonitorTest {

    private static final Pattern MONITOR = Pattern.compile("\\bsynchronized\\b|\\.(wait|notify|notifyAll)\\(");

    @Test
    void noEmittedClassUsesAMonitor() {
        List<String> found = new ArrayList<>();
        for (OpenCqrsAdapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            for (File example : Path.of("examples").toFile().listFiles(File::isDirectory)) {
                for (Map.Entry<String, String> file : Generated.generate(adapter, example.getName()).entrySet()) {
                    if (!file.getKey().startsWith("src/main/java/")) {
                        continue;
                    }
                    file.getValue().lines().filter(line -> MONITOR.matcher(line).find())
                            .forEach(line -> found.add(example.getName() + " " + file.getKey() + ": " + line.strip()));
                }
            }
        }
        assertThat(found).isEmpty();
    }
}
