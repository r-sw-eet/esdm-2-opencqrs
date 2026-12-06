package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/** Catches a compose that keeps EventSourcingDB 1.2.x (about 11 fsync per write) or floats on `latest`. */
class EsdbImageTest {

    private static final String REPOSITORY = "thenativeweb/eventsourcingdb:";
    private static final int[] MINIMUM = {1, 3, 0};

    @Test
    void theEmittedComposePinsEventSourcingDbAtLeastTheMinimum() {
        var model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/todo/model")));
        assertPinnedAtLeastMinimum(new OpenCqrsAdapter().generate(model, new LinkedHashMap<>()).files().get("compose.yaml"));
    }

    @Test
    void theReferenceAppPinsTheSameMinimum() throws IOException {
        assertPinnedAtLeastMinimum(Files.readString(Path.of("reference/todo/compose.yaml")));
    }

    @SuppressWarnings("unchecked")
    private static void assertPinnedAtLeastMinimum(String compose) {
        Map<String, Map<String, Object>> services = (Map<String, Map<String, Object>>) new Yaml().<Map<String, Object>>load(compose).get("services");
        List<String> images = services.values().stream()
                .map(service -> Objects.toString(service.get("image"), ""))
                .filter(image -> image.startsWith(REPOSITORY))
                .toList();
        assertThat(images).hasSize(1);

        String tag = images.getFirst().substring(REPOSITORY.length());
        assertThat(tag).as("the image tag must be a pinned x.y.z version").matches("\\d+\\.\\d+\\.\\d+");
        String[] parts = tag.split("\\.");
        int order = 0;
        for (int i = 0; i < 3 && order == 0; i++) {
            order = Integer.compare(Integer.parseInt(parts[i]), MINIMUM[i]);
        }
        assertThat(order).as(REPOSITORY + tag + " is older than 1.3.0").isGreaterThanOrEqualTo(0);
    }
}
