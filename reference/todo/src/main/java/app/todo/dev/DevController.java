package app.todo.dev;

import app.todo.support.Store;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Dev-only window onto the app for an external domain console (1003): the model catalog, the
 * authoring BPMN and the raw event stream. It is there only with DEV_CONSOLE=true - never set that in production.
 */
@RestController
@Conditional(DevConsole.class)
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

    /** The newest {@value #WINDOW} events, mapped to the uniform 1003 row shape, newest first. */
    @GetMapping(value = "/_dev/events", produces = MediaType.APPLICATION_JSON_VALUE)
    public List<Map<String, Object>> devEvents() {
        return store.recent(WINDOW);
    }

    private static String classpath(String name) {
        try {
            return new ClassPathResource(name).getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to read " + name, e);
        }
    }
}
