package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** The files the generator writes for an example of this repo. */
final class Generated {

    private Generated() {}

    static Map<String, String> library(OpenCqrsAdapter adapter) {
        return generate(adapter, "library");
    }

    static Map<String, String> generate(OpenCqrsAdapter adapter, String app) {
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/" + app + "/model")));
        Map<String, Object> options = new LinkedHashMap<>();
        Path wiring = Path.of("examples/" + app + "/external-systems");
        if (wiring.toFile().isDirectory()) {
            options.put("wiring", Wiring.load(wiring));
        }
        return adapter.generate(model, options).files();
    }
}
