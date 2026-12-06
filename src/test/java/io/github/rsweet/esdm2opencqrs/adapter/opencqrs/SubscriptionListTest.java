package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** GET /health/subscriptions: every subscription of the model is listed from the first boot on, process managers included. */
class SubscriptionListTest {

    private static final String NAME = "w3-opencqrs-t-mongo";
    private static final int PORT = Containers.freePort();
    private static final Pattern ID = Pattern.compile("public static final String ID = \"([^\"]+)\";");
    private static final Pattern START = Pattern.compile("public Subscription\\.Start start\\(\\) \\{\\s*return Subscription\\.Start\\.(\\w+);");

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import java.util.*;
            public final class Drive {
                // What the worker does at boot, then what /health/subscriptions answers.
                public static List<String> listed(com.mongodb.client.MongoDatabase database, Map<String, String> starts) {
                    Map<String, Subscription.Start> typed = new LinkedHashMap<>();
                    starts.forEach((id, start) -> typed.put(id, Subscription.Start.valueOf(start)));
                    new Cursor(database).ensure(typed, () -> 42L);
                    List<String> ids = new ArrayList<>();
                    for (Registry.Status status : new Registry(database).statuses()) {
                        ids.add(status.id());
                    }
                    return ids;
                }
            }
            """;

    private static MongoClient client;
    private static MongoDatabase database;
    private static InMemoryJava runtime;

    @BeforeAll
    static void start() {
        client = MongoClients.create(Containers.mongo(NAME, PORT));
        database = client.getDatabase("listing");
        runtime = RuntimeHarness.compile(false, Map.of("t.drive.Drive", DRIVE));
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        Containers.remove(NAME);
    }

    /** Catches a subscription left out of the listing until its first event: the process manager was missing. */
    @Test
    @SuppressWarnings("unchecked")
    void everySubscriptionOfTheModelIsListedAfterTheFirstBoot() {
        for (OpenCqrsAdapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            database.drop();
            Map<String, String> files = RuntimeHarness.generate(adapter, "library");
            Map<String, Object> modules = JsonMapper.builder().build().readValue(files.get("modules.json"), Map.class);
            List<Map<String, Object>> named = (List<Map<String, Object>>) ((Map<String, Object>) modules.get("names")).get("subscriptions");

            // Spring hands the worker every bean of this type: these are the subscriptions it boots.
            Map<String, String> emitted = new LinkedHashMap<>();
            files.forEach((path, code) -> {
                if (path.endsWith(".java") && code.contains("@Component") && code.contains(" implements Subscription.Definition")) {
                    Matcher id = ID.matcher(code);
                    Matcher start = START.matcher(code);
                    assertThat(id.find()).as(path).isTrue();
                    assertThat(start.find()).as(path).isTrue();
                    emitted.put(id.group(1), start.group(1));
                }
            });
            Map<String, String> expected = new LinkedHashMap<>();
            for (Map<String, Object> entry : named) {
                expected.put((String) entry.get("id"), String.valueOf(entry.get("start")).toUpperCase());
            }
            assertThat(expected).as("the model's list").containsKey("pm_loan_watch_1").hasSize(11);
            assertThat(emitted).as(adapter.name() + ": the emitted subscriptions and their starts").isEqualTo(expected);

            List<String> listed = (List<String>) runtime.call("t.drive.Drive", "listed", database, emitted);
            assertThat(listed).as(adapter.name() + ": /health/subscriptions").containsExactlyInAnyOrderElementsOf(expected.keySet());
        }
    }
}
