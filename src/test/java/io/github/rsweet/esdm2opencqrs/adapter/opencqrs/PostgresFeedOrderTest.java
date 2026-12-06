package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.InvocationTargetException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * Runs the emitted PostgreSQL store client against a real PostgreSQL and follows the feed the way
 * every {@code @EventHandling} processor does (projections, policies, process managers, outbound).
 * Catches an append that lets a later id commit before an earlier one: the feed's cursor then passes
 * the earlier event and that event is never handled.
 */
class PostgresFeedOrderTest {

    private static final String CLIENT = "com.opencqrs.esdb.client.";

    private static final String NAME = "w3-opencqrs-t-pg";
    private static final int PORT = Containers.freePort();

    /**
     * The real mapper, with a hook that runs inside the append's transaction: after the store call inserted
     * the events under the lock, when its answer is read, before the commit.
     */
    private static final String HOLDING_MAPPER = """
            package t.drive;
            public class HoldingMapper extends tools.jackson.databind.json.JsonMapper {
                public static volatile java.util.function.Consumer<Object> beforeWrite = value -> {};
                private static final ThreadLocal<Object> written = new ThreadLocal<>();
                @Override
                public String writeValueAsString(Object value) {
                    written.set(value);
                    return super.writeValueAsString(value);
                }
                @Override
                public <T> T readValue(String content, Class<T> type) {
                    Object value = written.get();
                    written.remove();
                    if (value != null) {
                        beforeWrite.accept(value);
                    }
                    return super.readValue(content, type);
                }
            }
            """;
    private static PGSimpleDataSource dataSource;
    private static InMemoryJava store;

    @BeforeAll
    static void startPostgres() throws Exception {
        dataSource = new PGSimpleDataSource();
        dataSource.setURL(Containers.postgres(NAME, PORT));
        dataSource.setUser("app");
        dataSource.setPassword("app");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(PostgresBootstrap.schema());
        }
        store = RuntimeHarness.compile(true, Map.of("t.drive.HoldingMapper", HOLDING_MAPPER));
    }

    @AfterAll
    static void stopPostgres() {
        Containers.remove(NAME);
    }

    @BeforeEach
    void emptyStore() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE eventstore RESTART IDENTITY");
        }
        hold(value -> {});
    }

    /**
     * A holds id 1 uncommitted while B, another process, appends. Without ordered commits B gets id 2 and commits first,
     * the feed moves its cursor to 2 and event 1 is lost.
     */
    @Test
    void aFeedNeverPassesAnEventThatCommitsLater() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        hold(value -> {
            if (String.valueOf(value).contains("hold=true")) {
                inside.countDown();
                await(release, 10);
            }
        });

        Object client = client();
        Set<Long> seen = new ConcurrentSkipListSet<>();
        Thread feed = follow(client, seen);

        Thread a = Thread.ofPlatform().start(() -> write(client, "/a/1", Map.of(), Map.of("hold", true)));
        assertThat(inside.await(10, TimeUnit.SECONDS)).as("A has inserted and holds its transaction").isTrue();
        // Another process: its append is not queued behind A's in this client, only the store orders them.
        Object other = client();
        Thread b = Thread.ofPlatform().start(() -> write(other, "/b/1", Map.of()));
        b.join(1000);
        awaitSize(seen, 1, Duration.ofSeconds(1));
        release.countDown();
        a.join(10_000);
        b.join(10_000);

        awaitSize(seen, 3, Duration.ofSeconds(3));
        feed.interrupt();
        feed.join(5000);
        assertThat(seen).as("events the feed handled").containsExactlyElementsOf(storedIds());
    }

    /** The bench shape: many concurrent appenders while the feed polls. Each lost event shows as a gap. */
    @Test
    void concurrentAppendsReachTheFeedComplete() throws Exception {
        Object client = client();
        Set<Long> seen = new ConcurrentSkipListSet<>();
        Thread feed = follow(client, seen);

        List<Thread> writers = new ArrayList<>();
        for (int w = 0; w < 16; w++) {
            int writer = w;
            writers.add(Thread.ofPlatform().start(() -> {
                for (int i = 0; i < 150; i++) {
                    write(client, "/w" + writer + "/" + i, Map.of());
                }
            }));
        }
        for (Thread writer : writers) {
            writer.join(60_000);
        }

        awaitSize(seen, 16 * 150, Duration.ofSeconds(5));
        feed.interrupt();
        feed.join(5000);
        assertThat(storedIds()).hasSize(16 * 150);
        assertThat(new TreeSet<>(storedIds())).as("events stored but never handled")
                .containsExactlyElementsOf(seen);
    }

    /** An append by this process reaches an idle feed at once, not after the fallback poll interval. */
    @Test
    void anAppendWakesAnIdleFeed() throws Exception {
        Object client = client(Duration.ofSeconds(30));
        Set<Long> seen = new ConcurrentSkipListSet<>();
        Thread feed = follow(client, seen);
        Thread.sleep(200);

        for (int i = 1; i <= 5; i++) {
            long started = System.nanoTime();
            write(client, "/idle/" + i, Map.of());
            awaitSize(seen, i, Duration.ofSeconds(5));
            long millis = (System.nanoTime() - started) / 1_000_000;
            assertThat(seen).as("append %d handled", i).hasSize(i);
            assertThat(millis).as("append %d reached the feed after %d ms", i, millis).isLessThan(1000);
        }
        feed.interrupt();
        feed.join(5000);
    }

    // ---- driving the emitted client ------------------------------------------------------------

    private static Object client() throws Exception {
        return client(Duration.ofMillis(1));
    }

    private static Object client(Duration pollInterval) throws Exception {
        Object mapper = store.type("t.drive.HoldingMapper").getConstructor().newInstance();
        return store.type("t.store.PostgresEventStoreClient").getConstructors()[0]
                .newInstance(dataSource, mapper, pollInterval);
    }

    private static void hold(Consumer<Object> beforeWrite) {
        try {
            store.type("t.drive.HoldingMapper").getField("beforeWrite").set(null, beforeWrite);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @SafeVarargs
    private static void write(Object client, String subject, Map<String, Object>... data) {
        try {
            List<Object> candidates = new ArrayList<>();
            for (Map<String, Object> payload : data) {
                candidates.add(store.type(CLIENT + "EventCandidate").getConstructors()[0]
                        .newInstance("test", subject, "test.thing.happened", payload));
            }
            client.getClass().getMethod("write", List.class, List.class).invoke(client, candidates, List.of());
        } catch (InvocationTargetException e) {
            throw new AssertionError("append failed", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** Observes the root subject recursively, from the start, like the emitted processors do. */
    private static Thread follow(Object client, Set<Long> seen) throws Exception {
        Object recursive = store.type(CLIENT + "Option$Recursive").getConstructor().newInstance();
        Consumer<Object> consumer = event -> {
            try {
                seen.add(Long.parseLong((String) event.getClass().getMethod("id").invoke(event)));
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        };
        return Thread.ofPlatform().daemon().start(() -> {
            try {
                client.getClass().getMethod("observe", String.class, Set.class, Consumer.class)
                        .invoke(client, "/", Set.of(recursive), consumer);
            } catch (ReflectiveOperationException ignored) {
                // interrupted: the feed stops
            }
        });
    }

    private static List<Long> storedIds() throws SQLException {
        List<Long> ids = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT id FROM eventstore ORDER BY id")) {
            while (rows.next()) {
                ids.add(rows.getLong(1));
            }
        }
        return ids;
    }

    private static void awaitSize(Set<Long> seen, int size, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (seen.size() < size && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    private static void await(CountDownLatch latch, int seconds) {
        try {
            latch.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

}
