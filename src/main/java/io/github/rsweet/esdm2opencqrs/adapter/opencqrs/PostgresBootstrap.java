package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

/**
 * The Postgres-backed variant of the stack-fixed files. Everything the model drives is identical to
 * the EventSourcingDB target; only the event store behind {@code EventStoreClient} differs.
 */
final class PostgresBootstrap {

    private PostgresBootstrap() {}

    /**
     * @param group the OpenCQRS group id; a fork published through JitPack serves the modules under
     *     {@code com.github.<owner>.<repo>} rather than {@code com.opencqrs}
     * @param repository where to resolve that group from, or empty for Maven Central only
     */
    static String pom(String appName, String group, String opencqrsVersion, String repository) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>

                    <parent>
                        <groupId>org.springframework.boot</groupId>
                        <artifactId>spring-boot-starter-parent</artifactId>
                        <version>{{boot}}</version>
                        <relativePath/>
                    </parent>

                    <groupId>app</groupId>
                    <artifactId>{{app}}</artifactId>
                    <version>{{version}}</version>
                    <name>{{app}}</name>
                    <description>Generated from an ESDM model - Spring Boot + OpenCQRS on PostgreSQL</description>

                    <properties>
                        <java.version>21</java.version>
                        <opencqrs.version>{{opencqrs}}</opencqrs.version>
                    </properties>{{repositories}}

                    <dependencies>
                        <dependency>
                            <groupId>{{group}}</groupId>
                            <artifactId>framework-spring-boot-starter</artifactId>
                            <version>${opencqrs.version}</version>
                            <exclusions>
                                <!-- The EventSourcingDB client is auto-configured by this starter; this app
                                     supplies its own EventStoreClient over PostgreSQL instead. -->
                                <exclusion>
                                    <groupId>{{group}}</groupId>
                                    <artifactId>esdb-client-spring-boot-starter</artifactId>
                                </exclusion>
                            </exclusions>
                        </dependency>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-web</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-data-mongodb</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.opentelemetry</groupId>
                            <artifactId>opentelemetry-sdk</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>io.opentelemetry</groupId>
                            <artifactId>opentelemetry-exporter-otlp</artifactId>
                            <exclusions>
                                <exclusion>
                                    <groupId>io.opentelemetry</groupId>
                                    <artifactId>opentelemetry-exporter-sender-okhttp</artifactId>
                                </exclusion>
                            </exclusions>
                        </dependency>
                        <dependency>
                            <groupId>io.opentelemetry</groupId>
                            <artifactId>opentelemetry-exporter-sender-jdk</artifactId>
                        </dependency>
                        <dependency>
                            <groupId>org.postgresql</groupId>
                            <artifactId>postgresql</artifactId>
                        </dependency>

                        <dependency>
                            <groupId>{{group}}</groupId>
                            <artifactId>framework-test</artifactId>
                            <version>${opencqrs.version}</version>
                            <scope>test</scope>
                        </dependency>
                        <dependency>
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-test</artifactId>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>

                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.springframework.boot</groupId>
                                <artifactId>spring-boot-maven-plugin</artifactId>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """
                .replace("{{app}}", appName)
                .replace("{{boot}}", Bootstrap.SPRING_BOOT_VERSION)
                .replace("{{group}}", group)
                .replace("{{opencqrs}}", opencqrsVersion)
                .replace("{{repositories}}", repositories(repository))
                .replace("{{version}}", Bootstrap.APP_VERSION);
    }

    /** Rendered at the emitted pom's own indentation, so it is built by hand rather than as a text block. */
    private static String repositories(String repository) {
        if (repository.isEmpty()) {
            return "";
        }
        return "\n\n    <repositories>\n"
                + "        <!-- The event-store seam is not in a Maven Central release yet. -->\n"
                + "        <repository>\n"
                + "            <id>opencqrs-fork</id>\n"
                + "            <url>" + repository + "</url>\n"
                + "        </repository>\n"
                + "    </repositories>";
    }

    /**
     * Same image as the EventSourcingDB target, plus an overlay of the local Maven repository. The
     * OpenCQRS build carrying the {@code EventStoreClient} interface is not on Maven Central, so the
     * builder cannot resolve it; drop the artifacts into {@code .m2-overlay/} to build this app.
     * Once the upstream change lands, delete the overlay and this comment.
     */
    static String dockerfile(String appName) {
        return """
                FROM maven:3.9-eclipse-temurin-21 AS build
                WORKDIR /build
                # Prototype only: the interface-bearing OpenCQRS build is not published yet.
                COPY .m2-overlay/ /root/.m2/repository/
                COPY pom.xml .
                RUN mvn -B -q dependency:go-offline
                COPY src ./src
                RUN mvn -B -q package -DskipTests

                FROM eclipse-temurin:21-jre
                WORKDIR /app
                COPY --from=build /build/target/{{app}}-{{version}}.jar app.jar
                # The repair CLI of the worker role: ops status [--alive], retry, skip, retry-instance, skip-instance.
                COPY ops /usr/local/bin/ops
                RUN chmod 0755 /usr/local/bin/ops
                EXPOSE 8080
                ENTRYPOINT ["java", "-jar", "/app/app.jar"]
                """
                .replace("{{app}}", appName)
                .replace("{{version}}", Bootstrap.APP_VERSION);
    }

    static String compose() {
        return """
                # Generated stack: eventstore (PostgreSQL), readstore (MongoDB read models),
                # api (HTTP: commands, queries, health) and worker (subscriptions), one image in two roles.
                {{deploy}}
                services:
                  eventstore:
                    image: postgres:17
                    environment:
                      POSTGRES_DB: app
                      POSTGRES_USER: app
                      POSTGRES_PASSWORD: "${POSTGRES_PASSWORD:-}"
                    volumes:
                      - postgres-data:/var/lib/postgresql/data
                    restart: unless-stopped
                    # The app opens its pool at boot, so it waits for a server on TCP.
                    healthcheck:
                      test: ["CMD-SHELL", "pg_isready -h 127.0.0.1 -U app -d app"]
                      # every second while it starts, every 30 s once it answers (Docker Engine 25 or later)
                      interval: 30s
                      timeout: 5s
                      retries: 3
                      start_period: 120s
                      start_interval: 1s
                    # compose starts nothing without this variable; ${NAME:?} would stop the local stack too
                    secrets: [eventstore]

                """
                .replace("{{deploy}}", Bootstrap.deployNote("POSTGRES_PASSWORD"))
                + Bootstrap.readStoreService()
                + Bootstrap.appServices("eventstore", java.util.List.of(
                        "POSTGRES_URL: \"jdbc:postgresql://eventstore:5432/app\"",
                        "POSTGRES_USER: app",
                        "POSTGRES_PASSWORD: \"${POSTGRES_PASSWORD:-}\""))
                + """
                volumes:
                  postgres-data:
                  mongo-data:

                """
                + Bootstrap.secrets("POSTGRES_PASSWORD");
    }

    static String composeOverride() {
        return Bootstrap.composeOverride("""
                    environment:
                      POSTGRES_PASSWORD: app
                    ports:
                      - "127.0.0.1:5433:5432"
                """, "POSTGRES_PASSWORD: app");
    }

    static String envExample() {
        return """
                # api (HTTP), worker (subscriptions) or all (both, for local debugging)
                APP_ROLE=all
                HTTP_PORT=8080
                # The domain console of proposal 1003 (/_dev/* and CORS); leave it out in production.
                DEV_CONSOLE=true

                MONGO_DB=app
                MONGO_URL=mongodb://readstore:27017

                POSTGRES_URL=jdbc:postgresql://eventstore:5432/app
                POSTGRES_USER=app
                POSTGRES_PASSWORD=app
                """;
    }

    static String applicationProperties(String appName) {
        return """
                spring.application.name={{app}}

                server.port=${HTTP_PORT:8080}
                # A stop answers the requests it has before the stores are closed (support/Stop).
                server.shutdown=graceful
                # A body above the limit is read to its end, so that its sender sees the answer.
                server.tomcat.max-swallow-size=64MB

                # A reaction's command carries what caused it into its own events (support/Write reads it back).
                opencqrs.metadata.propagation.keys=causation

                eventstore.url=${POSTGRES_URL:jdbc:postgresql://localhost:5432/app}
                eventstore.username=${POSTGRES_USER:app}
                eventstore.password=${POSTGRES_PASSWORD:}

                # Spring Boot 4 moved these off spring.data.mongodb.* (deprecated at error level).
                spring.mongodb.uri=${MONGO_URL:mongodb://localhost:27017}
                spring.mongodb.database=${MONGO_DB:app}
                """
                .replace("{{app}}", appName);
    }

    static String eventStoreConfiguration(String basePackage) {
        return """
                package {{pkg}}.config;

                import {{pkg}}.store.PostgresEventStoreClient;
                import {{pkg}}.support.Store;
                import com.opencqrs.esdb.client.EventStoreClient;
                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import tools.jackson.databind.ObjectMapper;

                /**
                 * Binds the CQRS framework to PostgreSQL. The framework talks to the store through
                 * {@link EventStoreClient} only, so swapping the implementation swaps the event store.
                 */
                @Configuration
                public class EventStoreConfiguration {

                    @Bean
                    public Store.Login eventStoreLogin(@Value("${eventstore.url}") String url,
                            @Value("${eventstore.username}") String user, @Value("${eventstore.password}") String password) {
                        return new Store.Login(url, user, password);
                    }

                    @Bean
                    public Store.Connections eventStoreConnections(Store.Login login,
                            @Value("${eventstore.connections:" + Store.COMMAND_POOL + "}") int size,
                            @Value("${eventstore.feed-connections:" + Store.FEED_POOL + "}") int feeds) {
                        return Store.Connections.of(login, size, feeds);
                    }

                    @Bean
                    public EventStoreClient eventStoreClient(Store.Connections connections, ObjectMapper objectMapper) {
                        return new PostgresEventStoreClient(connections.appends(), connections.commands(), objectMapper);
                    }

                    /** The event store port the subscriptions, the boundaries and the health route read through. */
                    @Bean
                    public Store store(Store.Connections connections, ObjectMapper objectMapper) {
                        return new Store(connections, objectMapper);
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    static String storeClient(String basePackage) {
        return """
                package {{pkg}}.store;

                import com.opencqrs.esdb.client.ClientException;
                import com.opencqrs.esdb.client.Event;
                import com.opencqrs.esdb.client.EventCandidate;
                import com.opencqrs.esdb.client.EventStoreClient;
                import com.opencqrs.esdb.client.Option;
                import com.opencqrs.esdb.client.Precondition;
                import java.sql.Connection;
                import java.sql.PreparedStatement;
                import java.sql.ResultSet;
                import java.sql.SQLException;
                import java.sql.Timestamp;
                import java.util.ArrayDeque;
                import java.util.ArrayList;
                import java.util.LinkedHashMap;
                import java.util.List;
                import java.util.Map;
                import java.util.Set;
                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.ExecutionException;
                import java.util.concurrent.TimeUnit;
                import java.util.concurrent.TimeoutException;
                import java.util.concurrent.locks.ReentrantLock;
                import java.util.function.Consumer;
                import tools.jackson.databind.ObjectMapper;
                import {{pkg}}.support.Failure;
                import {{pkg}}.support.Store;
                import {{pkg}}.support.Telemetry;

                /**
                 * An {@link EventStoreClient} over a single PostgreSQL table, so the app can run on Postgres
                 * instead of EventSourcingDB without any change to command handling, projections or the HTTP
                 * surface. Unlike EventSourcingDB this store keeps a real per-subject {@code playhead}.
                 *
                 * <p>The {@code com.opencqrs.esdb.client} imports are not a mistake: that package holds the
                 * framework's event vocabulary - {@link Event}, {@link Option}, {@link Precondition} - which
                 * every store speaks, whatever database sits behind it.
                 */
                public class PostgresEventStoreClient implements EventStoreClient {

                    private static final String COLUMNS =
                            "id, source, subject, type, spec_version, data, playhead, recorded_on";
                    private static final String CONTENT_TYPE = "application/json";
                    private static final String UNIQUE_VIOLATION = "23505";
                    // The state eventstore_append_v1 raises for a precondition that does not hold.
                    private static final String PRECONDITION_FAILED = "P0409";

                    private final Store.Source appends;
                    private final Store.Source reads;
                    private final ObjectMapper objectMapper;

                    public PostgresEventStoreClient(Store.Source appends, Store.Source reads, ObjectMapper objectMapper) {
                        this.appends = appends;
                        this.reads = reads;
                        this.objectMapper = objectMapper;
                    }

                    /**
                     * Group commit (blueprint AppendQueue): an append waits in this queue, a drain takes up to
                     * {@link Store#APPEND_BATCH} of them into one transaction and one call of
                     * {@code eventstore_append_batch_v1}, each in its own subtransaction, and the next drain starts when
                     * that one committed. The whole append is bounded by {@link Store#WRITE_DEADLINE_MS}.
                     */
                    @Override
                    @SuppressWarnings("unchecked")
                    public List<Event> write(List<EventCandidate> eventCandidates, List<Precondition> preconditions) {
                        Map<String, Object> item = item(eventCandidates, preconditions);
                        List<Integer> sizes = new ArrayList<>();
                        for (Object event : (List<Object>) item.get("events")) {
                            sizes.add(objectMapper.writeValueAsBytes(event).length);
                        }
                        return Telemetry.write(Telemetry.POSTGRESQL, sizes, () -> enqueue(item, eventCandidates), written -> false);
                    }

                    private List<Event> enqueue(Map<String, Object> item, List<EventCandidate> eventCandidates) {
                        Pending pending = new Pending(item, eventCandidates, new CompletableFuture<>(),
                                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Store.WRITE_DEADLINE_MS));
                        boolean start;
                        queueLock.lock();
                        try {
                            queue.add(pending);
                            start = !draining;
                            draining = true;
                        } finally {
                            queueLock.unlock();
                        }
                        if (start) {
                            DRAINS.execute(this::drain);
                        }
                        try {
                            return pending.result().get(Store.WRITE_DEADLINE_MS + Store.ANSWER_GRACE_MS, TimeUnit.MILLISECONDS);
                        } catch (TimeoutException late) {
                            RuntimeException failure = late();
                            pending.result().completeExceptionally(failure);
                            throw failure;
                        } catch (InterruptedException e) {
                            pending.result().cancel(false);
                            Thread.currentThread().interrupt();
                            throw new ClientException.InterruptedException("append interrupted", e);
                        } catch (ExecutionException e) {
                            if (e.getCause() instanceof RuntimeException failure) {
                                throw failure;
                            }
                            throw new IllegalStateException(e.getCause());
                        }
                    }

                    private static RuntimeException late() {
                        return new ClientException.TransportException(
                                "the event store did not take the append within " + Store.WRITE_DEADLINE_MS / 1_000 + " s",
                                new java.sql.SQLTransientConnectionException("no answer in time"));
                    }

                    private record Pending(Map<String, Object> item, List<EventCandidate> candidates, CompletableFuture<List<Event>> result,
                            long end) {

                        long left() {
                            return TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime());
                        }
                    }

                    // Platform threads: who holds the append lock must never wait for a carrier that the waiting appends occupy.
                    private static final java.util.concurrent.ExecutorService DRAINS = java.util.concurrent.Executors.newCachedThreadPool(
                            Thread.ofPlatform().daemon().name("append-drain-", 0).factory());

                    private final ReentrantLock queueLock = new ReentrantLock();
                    private final ArrayDeque<Pending> queue = new ArrayDeque<>();
                    private boolean draining;

                    // One batch in flight: the drain runs until the queue is empty, then the next append starts a new one.
                    private void drain() {
                        while (true) {
                            queueLock.lock();
                            try {
                                if (queue.isEmpty()) {
                                    draining = false;
                                    return;
                                }
                            } finally {
                                queueLock.unlock();
                            }
                            List<Pending> batch = new ArrayList<>();
                            try {
                                appends.within(Store.WRITE_DEADLINE_MS, connection -> {
                                    // Taken only now: an append whose time ends while there is no connection is never sent.
                                    take(batch);
                                    commit(connection, batch);
                                    return null;
                                });
                            } catch (Throwable failure) {
                                if (batch.isEmpty()) {
                                    take(batch);
                                }
                                // A drain that died here would leave every later append waiting for it.
                                fail(batch, failure instanceof SQLException sql ? failed("failed to append events", sql)
                                        : new IllegalStateException("the append failed unexpectedly", failure));
                            }
                        }
                    }

                    // Too little is left to send an append that gets no answer in this time.
                    private static final long LEAST_MS = 200;

                    private void take(List<Pending> batch) {
                        queueLock.lock();
                        try {
                            while (batch.size() < Store.APPEND_BATCH && !queue.isEmpty()) {
                                Pending next = queue.poll();
                                if (next.left() < LEAST_MS) {
                                    next.result().completeExceptionally(late());
                                } else if (!next.result().isDone()) {
                                    batch.add(next);
                                }
                            }
                        } finally {
                            queueLock.unlock();
                        }
                    }

                    @SuppressWarnings("unchecked")
                    private void commit(Connection connection, List<Pending> batch) throws SQLException {
                        if (batch.isEmpty()) {
                            return;
                        }
                        List<Object> items = new ArrayList<>();
                        for (Pending pending : batch) {
                            items.add(pending.item());
                        }
                        long left = Math.max(LEAST_MS, batch.stream().mapToLong(Pending::left).min().orElseThrow());
                        List<Object> results;
                        try {
                            // Its own transaction, so one round trip: lock, preconditions, inserts and notify run in the server.
                            results = Store.limited(connection, left, Store.WRITE_DEADLINE_MS, limited -> {
                                try (PreparedStatement statement =
                                        limited.prepareStatement("SELECT eventstore_append_batch_v1(?::jsonb, ?)")) {
                                    statement.setString(1, objectMapper.writeValueAsString(items));
                                    statement.setLong(2, Store.APPEND_LOCK);
                                    try (ResultSet rows = statement.executeQuery()) {
                                        rows.next();
                                        return objectMapper.readValue(rows.getString(1), List.class);
                                    }
                                }
                            });
                        } catch (SQLException e) {
                            // After a lost connection nobody knows whether the batch is stored: sent again, it would refuse itself.
                            if (batch.size() == 1 || Store.classify(e) == Failure.Kind.TRANSIENT) {
                                throw e;
                            }
                            // The statement as a whole failed (a payload the store refuses): each append answers for itself.
                            for (Pending pending : batch) {
                                try {
                                    commit(connection, List.of(pending));
                                } catch (SQLException own) {
                                    fail(List.of(pending), failed("failed to append events", own));
                                }
                            }
                            return;
                        }
                        SQLException readOnly = null;
                        for (int i = 0; i < batch.size(); i++) {
                            Pending pending = batch.get(i);
                            Map<String, Object> result = (Map<String, Object>) results.get(i);
                            if (result.get("events") instanceof List<?> written) {
                                pending.result().complete(events(pending.candidates(), (List<Map<String, Object>>) written));
                            } else {
                                pending.result().completeExceptionally(refused(result));
                                if (Store.READ_ONLY.equals(result.get("state"))) {
                                    readOnly = new SQLException(String.valueOf(result.get("message")), Store.READ_ONLY);
                                }
                            }
                        }
                        // Every append has its answer by now; the connection is the one to be left.
                        if (readOnly != null) {
                            throw readOnly;
                        }
                    }

                    private static void fail(List<Pending> batch, RuntimeException failure) {
                        batch.forEach(pending -> pending.result().completeExceptionally(failure));
                    }

                    // A precondition the store judged false, or a lost race on (subject, playhead), is a conflict; else the SQL state decides.
                    private static RuntimeException refused(Map<String, Object> result) {
                        String state = String.valueOf(result.get("state"));
                        String message = String.valueOf(result.get("message"));
                        if (PRECONDITION_FAILED.equals(state)) {
                            return violated(message);
                        }
                        if (UNIQUE_VIOLATION.equals(state)) {
                            return violated("concurrent append to the same subject");
                        }
                        return failed("failed to append events", new SQLException(message, state));
                    }

                    private static List<Event> events(List<EventCandidate> candidates, List<Map<String, Object>> written) {
                        List<Event> events = new ArrayList<>(candidates.size());
                        for (int i = 0; i < candidates.size(); i++) {
                            EventCandidate candidate = candidates.get(i);
                            Map<String, Object> row = written.get(i);
                            events.add(new Event(candidate.source(), candidate.subject(), candidate.type(), candidate.data(), "1.0",
                                    String.valueOf(row.get("id")), java.time.Instant.parse(String.valueOf(row.get("recordedOn"))),
                                    CONTENT_TYPE, null, null));
                        }
                        return events;
                    }

                    // One append as the store function reads it: its preconditions, then its events.
                    @SuppressWarnings("unchecked")
                    private Map<String, Object> item(List<EventCandidate> eventCandidates, List<Precondition> preconditions) {
                        List<Object> checks = new ArrayList<>();
                        for (Precondition precondition : preconditions) {
                            Map<String, Object> check = new LinkedHashMap<>();
                            switch (precondition) {
                                case Precondition.SubjectIsPristine pristine -> {
                                    check.put("kind", "pristine");
                                    check.put("subject", pristine.subject());
                                }
                                case Precondition.SubjectIsPopulated populated -> {
                                    check.put("kind", "populated");
                                    check.put("subject", populated.subject());
                                }
                                case Precondition.SubjectIsOnEventId onEventId -> {
                                    check.put("kind", "on-event");
                                    check.put("subject", onEventId.subject());
                                    check.put("eventId", onEventId.eventId());
                                }
                                case Precondition.EventQlQueryIsTrue query -> {
                                    String text = query.query().queryString();
                                    if (!text.startsWith(Store.GUARD_PREFIX)) {
                                        throw new ClientException.InvalidUsageException(
                                                "EventQL preconditions are specific to EventSourcingDB");
                                    }
                                    check.put("kind", "guard");
                                    check.putAll(objectMapper.readValue(text.substring(Store.GUARD_PREFIX.length()), Map.class));
                                }
                            }
                            checks.add(check);
                        }
                        List<Object> events = new ArrayList<>();
                        for (EventCandidate candidate : eventCandidates) {
                            Map<String, Object> event = new LinkedHashMap<>();
                            event.put("source", candidate.source());
                            event.put("subject", candidate.subject());
                            event.put("type", candidate.type());
                            event.put("data", candidate.data());
                            events.add(event);
                        }
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("preconditions", checks);
                        item.put("events", events);
                        return item;
                    }

                    @Override
                    public void read(String subject, Set<Option> options, Consumer<Event> eventConsumer) {
                        List<Event> events = new ArrayList<>();
                        try {
                            reads.within(Store.READ_DEADLINE_MS, connection -> {
                                read(connection, subject, options, events::add);
                                return null;
                            });
                        } catch (SQLException e) {
                            throw failed("failed to read events", e);
                        }
                        // The connection is back in its pool before anything else is done with the events.
                        events.forEach(eventConsumer);
                    }

                    /** The subscriptions of this app read through {@link Store#observe}; the framework's own handlers are not used. */
                    @Override
                    public void observe(String subject, Set<Option> options, Consumer<Event> eventConsumer) {
                        throw new UnsupportedOperationException("the feeds of this app read through Store.observe");
                    }

                    private void read(Connection connection, String subject, Set<Option> options, Consumer<Event> eventConsumer)
                            throws SQLException {
                        List<Object> parameters = new ArrayList<>();
                        String sql = query(connection, subject, options, parameters);

                        try (PreparedStatement statement = connection.prepareStatement(sql)) {
                            for (int i = 0; i < parameters.size(); i++) {
                                statement.setObject(i + 1, parameters.get(i));
                            }
                            try (ResultSet rows = statement.executeQuery()) {
                                while (rows.next()) {
                                    eventConsumer.accept(toEvent(rows));
                                }
                            }
                        }
                    }

                    private String query(Connection connection, String subject, Set<Option> options, List<Object> parameters)
                            throws SQLException {
                        StringBuilder sql = new StringBuilder("SELECT ").append(COLUMNS).append(" FROM eventstore WHERE ");

                        boolean recursive = options.stream().anyMatch(option -> option instanceof Option.Recursive);
                        if (recursive && "/".equals(subject)) {
                            sql.append("TRUE");
                        } else if (recursive) {
                            sql.append("(subject = ? OR subject LIKE ?)");
                            parameters.add(subject);
                            parameters.add(subject + "/%");
                        } else {
                            sql.append("subject = ?");
                            parameters.add(subject);
                        }

                        for (Option option : options) {
                            switch (option) {
                                case Option.LowerBoundInclusive bound -> {
                                    sql.append(" AND id >= ?");
                                    parameters.add(Long.parseLong(bound.id()));
                                }
                                case Option.LowerBoundExclusive bound -> {
                                    sql.append(" AND id > ?");
                                    parameters.add(Long.parseLong(bound.id()));
                                }
                                case Option.UpperBoundInclusive bound -> {
                                    sql.append(" AND id <= ?");
                                    parameters.add(Long.parseLong(bound.id()));
                                }
                                case Option.UpperBoundExclusive bound -> {
                                    sql.append(" AND id < ?");
                                    parameters.add(Long.parseLong(bound.id()));
                                }
                                case Option.FromLatestEvent latest -> {
                                    Long from = latestIdOfType(connection, latest.subject(), latest.type());
                                    if (from != null) {
                                        sql.append(" AND id >= ?");
                                        parameters.add(from);
                                    } else if (latest.ifEventIsMissing() == Option.FromLatestEvent.IfEventIsMissing.READ_NOTHING) {
                                        sql.append(" AND FALSE");
                                    }
                                }
                                case Option.Recursive ignored -> {}
                                case Option.Order ignored -> {}
                            }
                        }

                        boolean descending = options.stream()
                                .anyMatch(option -> option instanceof Option.Order order
                                        && order.type() == Option.Order.Type.ANTICHRONOLOGICAL);
                        sql.append(descending ? " ORDER BY id DESC" : " ORDER BY id ASC");

                        return sql.toString();
                    }

                    @SuppressWarnings("unchecked")
                    private Event toEvent(ResultSet rows) throws SQLException {
                        Timestamp recordedOn = rows.getTimestamp("recorded_on");
                        return new Event(
                                rows.getString("source"),
                                rows.getString("subject"),
                                rows.getString("type"),
                                objectMapper.readValue(rows.getString("data"), Map.class),
                                rows.getString("spec_version"),
                                String.valueOf(rows.getLong("id")),
                                recordedOn == null ? null : recordedOn.toInstant(),
                                CONTENT_TYPE,
                                null,
                                null);
                    }

                    private Long latestIdOfType(Connection connection, String subject, String type) throws SQLException {
                        try (PreparedStatement statement = connection.prepareStatement(
                                "SELECT max(id) FROM eventstore WHERE subject = ? AND type = ?")) {
                            statement.setString(1, subject);
                            statement.setString(2, type);
                            try (ResultSet rows = statement.executeQuery()) {
                                rows.next();
                                long value = rows.getLong(1);
                                return rows.wasNull() ? null : value;
                            }
                        }
                    }

                    /** The framework maps a 409 onto {@code ConcurrencyException}; the category marks it a lost race. */
                    private static ClientException violated(String message) {
                        return new ClientException.HttpException.HttpClientException("state conflict: " + message, 409);
                    }

                    // A connection-class failure is transient; any other state is the database refusing, which a retry repeats.
                    private static ClientException failed(String message, SQLException cause) {
                        return Store.classify(cause) == Failure.Kind.TRANSIENT
                                ? new ClientException.TransportException(message, cause)
                                : new Refused(message + ": " + cause.getMessage(), cause);
                    }

                    /** The database refused a statement for a reason no retry gets past; the SQL state is in its cause. */
                    public static final class Refused extends ClientException {
                        private static final long serialVersionUID = 1L;

                        public Refused(String message, SQLException cause) {
                            super(message, cause);
                        }
                    }
                }
                """
                .replace("{{pkg}}", basePackage);
    }

    static String readme(String appName, String domain) {
        String upgrade = """
                - Upgrade from an app that was generated before 0.3: stop it before the new one starts, once. The new one adds
                  columns to `eventstore`, and the older one misreads rows at that moment. The database of the older one has the
                  password `app`. Change it while the old stack runs:
                  `docker compose exec postgres psql -U app -c "ALTER USER app PASSWORD '...'"`, and set `POSTGRES_PASSWORD` to it.
                """;
        return Bootstrap.readme(appName, domain, Bootstrap.deployReadme("POSTGRES_PASSWORD", "long and random", upgrade))
                .replace(
                        "[EventSourcingDB](https://www.eventsourcingdb.io/), with MongoDB read models.",
                        "PostgreSQL as the event store, with MongoDB read models.")
                .replace(
                        "generators, so all of them can run against one store.",
                        "generators. The event log lives in the `eventstore` table, which keeps a real per-subject"
                                + " `playhead`.");
    }
}
