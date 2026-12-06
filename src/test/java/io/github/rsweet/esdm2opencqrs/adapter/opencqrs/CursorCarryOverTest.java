package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Blueprint cursor.carry_over (1001 M7) on a real read store: a renamed subscription starts at the old cursor. */
class CursorCarryOverTest {

    private static final String NAME = "w3-opencqrs-t-mongo";
    private static final int PORT = Containers.freePort();

    private static MongoClient client;
    private static MongoDatabase database;
    private static InMemoryJava runtime;
    private static Object cursor;

    @BeforeAll
    static void start() throws Exception {
        client = MongoClients.create(Containers.mongo(NAME, PORT));
        database = client.getDatabase("carryover");
        runtime = RuntimeHarness.compile(false, Map.of());
        cursor = runtime.type("t.support.Cursor").getConstructor(MongoDatabase.class).newInstance(database);
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
    }

    @BeforeEach
    void fresh() {
        database.drop();
    }

    private static Object on(String method, Object... arguments) throws Exception {
        for (var candidate : cursor.getClass().getMethods()) {
            if (candidate.getName().equals(method) && candidate.getParameterCount() == arguments.length) {
                return candidate.invoke(cursor, arguments);
            }
        }
        throw new AssertionError("no method " + method);
    }

    /** Catches a rename that starts the subscription from the beginning: every event would be handled twice. */
    @Test
    void aRenamedSubscriptionStartsAtTheOldCursorAndOnlyOnce() throws Exception {
        database.getCollection("subscriptions").insertOne(new Document("_id", "projection_tasks").append("id", "projection_tasks")
                .append("position", 42L).append("state", "running"));

        on("carryOver", "projection_tasks", "projection_tasks_1");
        assertThat(on("load", "projection_tasks_1")).isEqualTo(42L);
        assertThat(database.getCollection("subscriptions").countDocuments(new Document("_id", "projection_tasks"))).isZero();

        on("save", "projection_tasks_1", 50L);
        on("carryOver", "projection_tasks", "projection_tasks_1");
        assertThat(on("load", "projection_tasks_1")).as("a second boot keeps the newer cursor").isEqualTo(50L);
    }

    /** Catches a cursor of the framework's own progress table left behind at the rename. */
    @Test
    void aCursorOfTheOlderProgressTableIsCarriedOverToo() throws Exception {
        database.getCollection("event_handling_progress").insertOne(new Document("_id", "policy_fee:0").append("eventId", "17"));

        on("carryOver", "policy_fee", "policy_fee_1");

        assertThat(on("load", "policy_fee_1")).isEqualTo(17L);
    }

    /** Blueprint R3-3: a cursor has no position before its first save (null, not 0 or -1); only a PM instance uses -1. */
    @Test
    void aCursorHasNoPositionBeforeItsFirstSave() throws Exception {
        @SuppressWarnings({"unchecked", "rawtypes"})
        Object beginning = Enum.valueOf((Class) runtime.type("t.support.Subscription$Start"), "BEGINNING");
        on("ensure", Map.of("projection_tasks_1", beginning), (java.util.function.Supplier<Long>) () -> 7L);
        Document stored = database.getCollection("subscriptions").find(new Document("_id", "projection_tasks_1")).first();
        assertThat(stored).containsKey("position");
        assertThat(stored.get("position")).isNull();
        assertThat(on("load", "projection_tasks_1")).isNull();
        on("save", "projection_tasks_1", 0L);
        assertThat(on("load", "projection_tasks_1")).as("the store's first event, position 0, is a real cursor").isEqualTo(0L);
    }
}
