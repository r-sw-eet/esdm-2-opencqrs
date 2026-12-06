package app.todo.dev;

import app.todo.support.Store;
import app.todo.support.Subscription;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dev-only window onto the app for an external domain console (0004): the model catalog, the
 * authoring BPMN and the raw event stream. Not part of the domain API - never expose it in production.
 */
@RestController
public class DevController {

    private static final int WINDOW = 50;

    private final Store store;

    public DevController(Store store) {
        this.store = store;
    }

    @GetMapping(value = "/_dev/catalog", produces = MediaType.APPLICATION_JSON_VALUE)
    public String devCatalog() {
        return classpath("catalog.json");
    }

    @GetMapping(value = "/_dev/bpmn", produces = MediaType.APPLICATION_XML_VALUE)
    public String devBpmn() {
        return classpath("bpmn.xml");
    }

    /** The newest {@value #WINDOW} events, mapped to the uniform 0004 row shape, newest first. */
    @GetMapping(value = "/_dev/events", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<Map<String, Object>> devEvents() {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Subscription.Event event : store.recent(WINDOW)) {
            rows.add(row(event));
        }
        return rows;
    }

    private Map<String, Object> row(Subscription.Event event) {
        String[] segments = event.subject().split("/");
        Object payload = event.data() == null ? null : event.data().get("payload");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", event.id());
        row.put("aggregate", segments.length > 1 ? segments[1] : "");
        row.put("aggregate_id", segments.length > 0 ? segments[segments.length - 1] : "");
        row.put("playhead", store.playhead(event.id()));
        row.put("event", event.type());
        row.put("payload", payload);
        row.put("recorded_on", event.time() == null ? null : event.time().toString());
        return row;
    }

    private static String classpath(String name) {
        try {
            return new ClassPathResource(name).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to read " + name, e);
        }
    }
}
