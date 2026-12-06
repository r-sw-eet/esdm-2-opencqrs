package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The emitted read store port with the todo row on a real Mongo, written through a real MongoTemplate. */
class RowsTest {

    private static final String NAME = "w3-opencqrs-t-mongo";
    private static final int PORT = Containers.freePort();

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import t.read.tasks.tasks.TasksRow;
            import org.springframework.data.mongodb.core.MongoTemplate;
            import org.springframework.data.mapping.callback.EntityCallbacks;
            public final class Drive {
                // A template that runs the emitted save callback, as the app's context wires it.
                public static Rows<TasksRow> rows(com.mongodb.client.MongoClient client, String database) {
                    MongoTemplate mongo = new MongoTemplate(client, database);
                    mongo.setEntityCallbacks(EntityCallbacks.create(new RowPositions()));
                    return new Rows<>(mongo, TasksRow.class);
                }
                public static void upsert(Rows<TasksRow> rows, long position, String id, String title) {
                    Rows.at(position, () -> rows.upsert(new TasksRow(id, title, false)));
                }
                public static void delete(Rows<TasksRow> rows, long position, String id) {
                    Rows.at(position, () -> rows.delete(id));
                }
                public static String title(Rows<TasksRow> rows, String id) {
                    return rows.find(id).map(TasksRow::title).orElse(null);
                }
            }
            """;

    private static MongoClient client;
    private static InMemoryJava app;
    private static Object rows;
    private static Map<String, String> files;

    @BeforeAll
    static void start() {
        client = MongoClients.create(Containers.mongo(NAME, PORT));
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", "todo", "model")));
        files = new OpenCqrsAdapter().generate(model, new LinkedHashMap<>(Map.of("basePackage", "t"))).files();
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("t.support.Rows", files.get("src/main/java/t/support/Rows.java"));
        sources.put("t.support.RowPositions", files.get("src/main/java/t/support/RowPositions.java"));
        sources.put("t.read.tasks.tasks.TasksRow", files.get("src/main/java/t/read/tasks/tasks/TasksRow.java"));
        sources.put("t.drive.Drive", DRIVE);
        app = InMemoryJava.compile(sources);
        rows = app.call("t.drive.Drive", "rows", client, "rows");
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        Containers.remove(NAME);
    }

    @BeforeEach
    void freshStore() {
        client.getDatabase("rows").drop();
    }

    private static Object title(String id) {
        return app.call("t.drive.Drive", "title", rows, id);
    }

    /** Catches a replayed older event that sets a row back: the rename at 7 was lost when the add at 5 came again. */
    @Test
    void aReplayedOlderEventLeavesTheNewerRowAsItIs() {
        app.call("t.drive.Drive", "upsert", rows, 5L, "task-1", "added");
        app.call("t.drive.Drive", "upsert", rows, 7L, "task-1", "renamed");
        app.call("t.drive.Drive", "upsert", rows, 5L, "task-1", "added");

        assertThat(title("task-1")).isEqualTo("renamed");
        Document stored = client.getDatabase("rows").getCollection("rm_tasks").find(new Document("_id", "task-1")).first();
        assertThat(((Number) stored.get("_position")).longValue()).as("the row carries the event that wrote it").isEqualTo(7L);
    }

    /** Catches a deleted row brought back by a replay of the event that created it. */
    @Test
    void aReplayAfterTheDeleteDoesNotBringTheRowBack() {
        app.call("t.drive.Drive", "upsert", rows, 5L, "task-2", "added");
        app.call("t.drive.Drive", "upsert", rows, 7L, "task-2", "renamed");
        app.call("t.drive.Drive", "delete", rows, 9L, "task-2");
        app.call("t.drive.Drive", "upsert", rows, 5L, "task-2", "added");
        app.call("t.drive.Drive", "delete", rows, 9L, "task-2");

        assertThat(title("task-2")).isNull();
        assertThat(client.getDatabase("rows").getCollection("rm_tasks_deleted").find(new Document("_id", "task-2")).first())
                .as("the tombstone").isNotNull().containsEntry("_position", 9L);

        app.call("t.drive.Drive", "upsert", rows, 11L, "task-2", "again");
        assertThat(title("task-2")).as("a newer event may write the row again").isEqualTo("again");
    }

    /** The emitted projectors apply each event at its position, on both targets. */
    @Test
    void theEmittedProjectorAppliesAtTheEventsPosition() {
        for (OpenCqrsAdapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            String projector = RuntimeHarness.generate(adapter, "todo").get("src/main/java/app/todo/read/tasks/tasks/TasksProjector.java");
            assertThat(projector).as(adapter.name()).contains("Rows.at(raw.position(), () -> projectTasks(event));");
        }
    }
}
