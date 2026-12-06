package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Blueprint rows.page (1001 M13): the rows of a page and its total come from one read of the read store. */
class PageOneReadTest {

    private static final String MONGO = "w3-opencqrs-t-mongo";
    private static final int MONGO_PORT = Containers.freePort();

    private static final String DRIVE = """
            package t.drive;
            import t.support.*;
            import java.util.*;
            import com.mongodb.client.MongoCollection;
            import org.bson.Document;
            public final class Drive {
                public static Map<String, Object> page(MongoCollection<Document> collection, long from, long size) {
                    MongoStore store = new MongoStore(collection, Map.of(), document -> new LinkedHashMap<>(document),
                            Map.of("name", QueryEngine.Kind.BYTES));
                    QueryEngine.Page page = store.page(List.of(), List.of(new QueryEngine.SortKey("name", false, QueryEngine.Kind.BYTES)),
                            from, size);
                    List<Object> ids = new ArrayList<>();
                    page.rows().forEach(row -> ids.add(row.get("_id")));
                    return Map.of("ids", ids, "total", page.total());
                }
            }
            """;

    private static MongoClient client;
    private static MongoCollection<Document> rows;
    private static InMemoryJava app;

    @BeforeAll
    static void start() {
        client = MongoClients.create(Containers.mongo(MONGO, MONGO_PORT));
        rows = client.getDatabase("pageoneread").getCollection("rm_names");
        rows.drop();
        Map<String, String> extra = new java.util.LinkedHashMap<>();
        for (String name : List.of("QueryEngine", "Text", "Dyn", "MongoStore")) {
            extra.put("t.support." + name, io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Runtime.source(name, "t"));
        }
        extra.put("t.drive.Drive", DRIVE);
        app = RuntimeHarness.compile(false, extra);
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
    }

    private static Document row(String id) {
        return new Document("_id", id).append("name", id).append("_sort", new Document("name", id));
    }

    /** Catches a total counted in one read and rows read in another: a row projected in between sits in one only. */
    @Test
    @SuppressWarnings("unchecked")
    void aRowProjectedBetweenTheReadsOfOnePageShowsInBothHalvesOrNeither() {
        rows.insertMany(List.of(row("a"), row("b"), row("c")));
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger inserted = new AtomicInteger();
        MongoCollection<Document> projecting = (MongoCollection<Document>) Proxy.newProxyInstance(
                PageOneReadTest.class.getClassLoader(), new Class<?>[] {MongoCollection.class}, (proxy, method, arguments) -> {
                    Object answer;
                    try {
                        answer = method.invoke(rows, arguments);
                    } catch (InvocationTargetException failed) {
                        throw failed.getCause();
                    }
                    if (List.of("countDocuments", "find", "aggregate").contains(method.getName())) {
                        reads.incrementAndGet();
                        if (inserted.getAndIncrement() == 0) {
                            rows.insertOne(row("d"));
                        }
                    }
                    return answer;
                });

        Map<String, Object> page = (Map<String, Object>) app.call("t.drive.Drive", "page", projecting, 0L, 10L);

        List<Object> ids = (List<Object>) page.get("ids");
        assertThat(page.get("total")).as("total matches the rows shown, ids " + ids).isEqualTo((long) ids.size());
        assertThat(reads.get()).as("one read of the read store").isEqualTo(1);
        Map<String, Object> second = (Map<String, Object>) app.call("t.drive.Drive", "page", rows, 1L, 2L);
        assertThat(second).containsEntry("ids", List.of("b", "c")).containsEntry("total", 4L);
        Map<String, Object> past = (Map<String, Object>) app.call("t.drive.Drive", "page", rows, 9L, 2L);
        assertThat(past).containsEntry("ids", List.of()).containsEntry("total", 4L);
        Map<String, Object> none = (Map<String, Object>) app.call("t.drive.Drive", "page", rows, 0L, 0L);
        assertThat(none).containsEntry("ids", List.of()).containsEntry("total", 4L);
    }
}
