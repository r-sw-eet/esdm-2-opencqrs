package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The emitted users boundary {@code one-user-per-email} against a real EventSourcingDB: the check reads only
 * its instance's events, judges them, and hands the append a guard the store enforces.
 */
class BoundaryReadsTest {

    private static final String NAME = "w3-opencqrs-t-esdb";
    private static final int PORT = Containers.freePort();

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import java.util.*;
            import tools.jackson.databind.json.JsonMapper;
            public final class Drive {
                public static Store store(String url, String token) {
                    Store store = new Store(java.net.URI.create(url), token, JsonMapper.builder().build());
                    Boundaries.register(store);
                    return store;
                }
                public static Boundaries.Item user(String name, String id, String email) {
                    return Boundaries.item("identity", "user", name, "id", id, "email", email);
                }
                public static void store(Store store, String name, String id, String email) {
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("payload", Map.of("id", id, "email", email));
                    data.put("nimbusMeta", Map.of());
                    store.append(List.of(Map.of("source", "https://t.io", "subject", "/user/" + id,
                            "type", "accounts.user." + name, "data", data)), List.of());
                }
                public static List<com.opencqrs.esdb.client.Precondition> check(String name, String id, String email) {
                    return Boundaries.check(name.equals("registered") ? "register-user" : "remove-user",
                            List.of(user(name, id, email)));
                }
                // Appends one registration under the guards a check returned, as the framework sends them.
                public static RuntimeException append(Store store, String id, String email,
                        List<com.opencqrs.esdb.client.Precondition> guards) {
                    List<Map<String, Object>> preconditions = new ArrayList<>();
                    for (var guard : guards) {
                        var query = ((com.opencqrs.esdb.client.Precondition.EventQlQueryIsTrue) guard).query().queryString();
                        preconditions.add(Map.of("type", "isEventQlQueryTrue", "payload", Map.of("query", query)));
                    }
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("payload", Map.of("id", id, "email", email));
                    data.put("nimbusMeta", Map.of());
                    try {
                        store.append(List.of(Map.of("source", "https://t.io", "subject", "/user/" + id,
                                "type", "accounts.user.registered", "data", data)), preconditions);
                        return null;
                    } catch (RuntimeException e) {
                        return e;
                    }
                }
                public static boolean lostRace(Throwable failure) {
                    return Store.lostRace(failure);
                }
            }
            """;

    private static InMemoryJava app;
    private static Object store;

    @BeforeAll
    static void start() {
        String url = Containers.esdb(NAME, PORT);
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", "users", "model")));
        Map<String, String> files = new OpenCqrsAdapter().generate(model, Map.of("basePackage", "t")).files();
        Map<String, String> extra = new LinkedHashMap<>();
        for (String name : List.of("Boundaries", "BoundaryViolationException", "Dyn")) {
            extra.put("t.support." + name, files.get("src/main/java/t/support/" + name + ".java"));
        }
        extra.put("t.drive.Drive", DRIVE);
        app = RuntimeHarness.compile(false, extra);
        store = app.call("t.drive.Drive", "store", url, Containers.ESDB_TOKEN);
    }

    @AfterAll
    static void stop() {
        Containers.remove(NAME);
    }

    private static String email(String who) {
        return who + "-" + UUID.randomUUID() + "@x";
    }

    /** Catches a check that counts every user (Bob refused), ignores what is stored (a second Ada passes) or ignores removals. */
    @Test
    void theCheckRefusesOnlyASecondHolderOfTheSameAddress() {
        String ada = email("ada");
        String bob = email("bob");
        app.call("t.drive.Drive", "store", store, "registered", "a1", ada);

        assertThatThrownBy(() -> app.call("t.drive.Drive", "check", "registered", "a2", ada))
                .hasMessage("register-user breaks at-most-one-user of one-user-per-email");
        assertThat((List<?>) app.call("t.drive.Drive", "check", "registered", "b1", bob)).hasSize(1);

        app.call("t.drive.Drive", "store", store, "removed", "a1", ada);
        assertThat((List<?>) app.call("t.drive.Drive", "check", "registered", "a2", ada)).as("a removal frees the address")
                .hasSize(1);
    }

    /** Catches a guard that does not hold: a registration stored between the check and the append must refuse it. */
    @Test
    void anAddressTakenAfterTheCheckRefusesTheAppend() {
        String carol = email("carol");
        Object guards = app.call("t.drive.Drive", "check", "registered", "c1", carol);
        app.call("t.drive.Drive", "store", store, "registered", "elsewhere", email("dave"));
        assertThat(app.call("t.drive.Drive", "append", store, "c1", carol, guards))
                .as("another address in between does not matter").isNull();

        String erin = email("erin");
        Object late = app.call("t.drive.Drive", "check", "registered", "e1", erin);
        app.call("t.drive.Drive", "store", store, "registered", "e0", erin);
        Object refused = app.call("t.drive.Drive", "append", store, "e1", erin, late);
        assertThat(refused).as("the same address in between").isNotNull();
        assertThat(app.call("t.drive.Drive", "lostRace", refused)).isEqualTo(true);
    }
}
