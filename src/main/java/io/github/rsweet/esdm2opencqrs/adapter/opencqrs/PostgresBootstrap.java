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
                            <groupId>org.springframework.boot</groupId>
                            <artifactId>spring-boot-starter-jdbc</artifactId>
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
                # api (HTTP: commands, queries, health, dev) and worker (subscriptions), one image in two roles.
                services:
                  eventstore:
                    image: postgres:17
                    environment:
                      POSTGRES_DB: app
                      POSTGRES_USER: app
                      POSTGRES_PASSWORD: app
                    ports:
                      - "5433:5432"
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

                """
                + Bootstrap.readStoreService()
                + Bootstrap.appServices("eventstore", java.util.List.of(
                        "POSTGRES_URL: \"jdbc:postgresql://eventstore:5432/app\"",
                        "POSTGRES_USER: app",
                        "POSTGRES_PASSWORD: app"))
                + """
                volumes:
                  postgres-data:
                  mongo-data:
                """;
    }

    static String envExample() {
        return """
                HTTP_PORT=8080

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

                # A reaction's command carries what caused it into its own events (support/Write reads it back).
                opencqrs.metadata.propagation.keys=causation

                spring.datasource.url=${POSTGRES_URL:jdbc:postgresql://localhost:5432/app}
                spring.datasource.username=${POSTGRES_USER:app}
                spring.datasource.password=${POSTGRES_PASSWORD:app}
                # The event table is created by support/Store.prepare at boot, under a lock both roles share.
                spring.sql.init.mode=never

                # Spring Boot 4 moved these off spring.data.mongodb.* (deprecated at error level).
                spring.mongodb.uri=${MONGO_URL:mongodb://localhost:27017}
                spring.mongodb.database=${MONGO_DB:app}
                """
                .replace("{{app}}", appName);
    }

    static String schema() {
        return """
                -- Append-only event log. `id` orders the global stream; `playhead` is the per-subject
                -- sequence, and the unique constraint on (subject, playhead) is what makes a concurrent
                -- append to the same subject fail instead of interleaving.
                CREATE TABLE IF NOT EXISTS eventstore (
                    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    source       TEXT        NOT NULL,
                    subject      TEXT        NOT NULL,
                    type         TEXT        NOT NULL,
                    spec_version TEXT        NOT NULL DEFAULT '1.0',
                    data         JSONB       NOT NULL,
                    playhead     BIGINT      NOT NULL,
                    recorded_on  TIMESTAMPTZ NOT NULL DEFAULT now(),
                    CONSTRAINT eventstore_subject_playhead UNIQUE (subject, playhead)
                );

                CREATE INDEX IF NOT EXISTS eventstore_subject_idx ON eventstore (subject, id);
                CREATE INDEX IF NOT EXISTS eventstore_subject_prefix_idx ON eventstore (subject text_pattern_ops);

                -- One append: its preconditions, then its events, each on the next playhead of its subject.
                -- A precondition that does not hold raises P0409, which the client answers as a conflict.
                CREATE OR REPLACE FUNCTION eventstore_append(preconditions JSONB, events JSONB) RETURNS JSONB AS $$
                DECLARE
                    pre JSONB;
                    ev JSONB;
                    written JSONB := '[]'::jsonb;
                    next_playhead BIGINT;
                    row_id BIGINT;
                    row_at TIMESTAMPTZ;
                BEGIN
                    FOR pre IN SELECT * FROM jsonb_array_elements(preconditions) LOOP
                        IF pre->>'kind' = 'pristine'
                                AND EXISTS (SELECT 1 FROM eventstore WHERE subject = pre->>'subject') THEN
                            RAISE EXCEPTION USING ERRCODE = 'P0409', MESSAGE = 'subject is not pristine: ' || (pre->>'subject');
                        ELSIF pre->>'kind' = 'populated'
                                AND NOT EXISTS (SELECT 1 FROM eventstore WHERE subject = pre->>'subject') THEN
                            RAISE EXCEPTION USING ERRCODE = 'P0409', MESSAGE = 'subject is not populated: ' || (pre->>'subject');
                        ELSIF pre->>'kind' = 'on-event'
                                AND (SELECT max(id) FROM eventstore WHERE subject = pre->>'subject')::text
                                    IS DISTINCT FROM pre->>'eventId' THEN
                            RAISE EXCEPTION USING ERRCODE = 'P0409', MESSAGE = 'subject moved on: ' || (pre->>'subject');
                        ELSIF pre->>'kind' = 'guard' AND EXISTS (
                                SELECT 1 FROM eventstore e, jsonb_array_elements(pre->'clauses') c
                                WHERE e.id > COALESCE((pre->>'after')::bigint, 0) AND e.type = c->>'type'
                                    AND NOT EXISTS (SELECT 1 FROM jsonb_each(c->'fields') f
                                        WHERE (e.data->'payload'->f.key) IS DISTINCT FROM f.value)) THEN
                            RAISE EXCEPTION USING ERRCODE = 'P0409', MESSAGE = 'an event of the boundary arrived since it was read';
                        END IF;
                    END LOOP;
                    FOR ev IN SELECT * FROM jsonb_array_elements(events) LOOP
                        SELECT COALESCE(max(playhead), 0) + 1 INTO next_playhead FROM eventstore WHERE subject = ev->>'subject';
                        INSERT INTO eventstore (source, subject, type, spec_version, data, playhead)
                            VALUES (ev->>'source', ev->>'subject', ev->>'type', '1.0', ev->'data', next_playhead)
                            RETURNING id, recorded_on INTO row_id, row_at;
                        written := written || jsonb_build_array(jsonb_build_object('id', row_id,
                            'recordedOn', to_char(row_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"')));
                    END LOOP;
                    RETURN written;
                END $$ LANGUAGE plpgsql;

                -- Group commit: the appends that queued while the last commit ran share one transaction and one
                -- call. Each runs in its own subtransaction, so a refused one leaves the others in. Ids are taken
                -- under the store-wide lock, so they commit in order and a feed never passes a late one.
                CREATE OR REPLACE FUNCTION eventstore_append_batch(items JSONB, lock_key BIGINT) RETURNS JSONB AS $$
                DECLARE
                    item JSONB;
                    results JSONB := '[]'::jsonb;
                BEGIN
                    PERFORM pg_advisory_xact_lock(lock_key);
                    FOR item IN SELECT * FROM jsonb_array_elements(items) LOOP
                        BEGIN
                            results := results || jsonb_build_array(jsonb_build_object('events',
                                eventstore_append(item->'preconditions', item->'events')));
                        EXCEPTION WHEN OTHERS THEN
                            results := results || jsonb_build_array(jsonb_build_object('state', SQLSTATE, 'message', SQLERRM));
                        END;
                    END LOOP;
                    PERFORM pg_notify('eventstore', '');
                    RETURN results;
                END $$ LANGUAGE plpgsql;
                """;
    }

    static String eventStoreConfiguration(String basePackage) {
        return """
                package {{pkg}}.config;

                import {{pkg}}.store.PostgresEventStoreClient;
                import {{pkg}}.support.Store;
                import com.opencqrs.esdb.client.EventStoreClient;
                import java.time.Duration;
                import javax.sql.DataSource;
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

                    /** The command pool, built by the runtime with its connect and read deadlines. */
                    @Bean
                    public DataSource dataSource(@Value("${spring.datasource.url}") String url,
                            @Value("${spring.datasource.username}") String user, @Value("${spring.datasource.password}") String password) {
                        return Store.commandPool(url, user, password);
                    }

                    @Bean
                    public EventStoreClient eventStoreClient(DataSource dataSource, ObjectMapper objectMapper) {
                        return new PostgresEventStoreClient(dataSource, objectMapper, Duration.ofMillis(250));
                    }

                    /** The event store port the subscriptions, the boundaries and the health route read through. */
                    @Bean
                    public Store store(DataSource dataSource, ObjectMapper objectMapper,
                            @Value("${spring.datasource.url}") String url, @Value("${spring.datasource.username}") String user,
                            @Value("${spring.datasource.password}") String password) {
                        return new Store(dataSource, Store.feedPool(url, user, password), objectMapper);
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
                import java.time.Duration;
                import java.util.ArrayDeque;
                import java.util.ArrayList;
                import java.util.LinkedHashMap;
                import java.util.LinkedHashSet;
                import java.util.List;
                import java.util.Map;
                import java.util.Set;
                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.ExecutionException;
                import java.util.concurrent.TimeUnit;
                import java.util.concurrent.TimeoutException;
                import java.util.function.Consumer;
                import javax.sql.DataSource;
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
                    // The state eventstore_append raises for a precondition that does not hold.
                    private static final String PRECONDITION_FAILED = "P0409";
                    private static final long APPEND_LOCK = 4711;

                    private final DataSource dataSource;
                    private final ObjectMapper objectMapper;
                    private final Duration pollInterval;
                    private final Object appended = new Object();
                    private long appends;

                    public PostgresEventStoreClient(DataSource dataSource, ObjectMapper objectMapper, Duration pollInterval) {
                        this.dataSource = dataSource;
                        this.objectMapper = objectMapper;
                        this.pollInterval = pollInterval;
                    }

                    /**
                     * Group commit (blueprint AppendQueue): an append waits in this queue, a drain takes up to
                     * {@link Store#APPEND_BATCH} of them into one transaction and one call of
                     * {@code eventstore_append_batch}, each in its own subtransaction, and the next drain starts when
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
                        Pending pending = new Pending(item, eventCandidates, new CompletableFuture<>());
                        boolean start;
                        synchronized (queue) {
                            queue.add(pending);
                            start = !draining;
                            draining = true;
                        }
                        if (start) {
                            DRAINS.execute(this::drain);
                        }
                        try {
                            return pending.result().get(Store.WRITE_DEADLINE_MS, TimeUnit.MILLISECONDS);
                        } catch (TimeoutException late) {
                            pending.result().cancel(false);
                            throw new ClientException.TransportException(
                                    "the event store did not take the append within " + Store.WRITE_DEADLINE_MS / 1_000 + " s", late);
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

                    private record Pending(Map<String, Object> item, List<EventCandidate> candidates, CompletableFuture<List<Event>> result) {}

                    private static final java.util.concurrent.ExecutorService DRAINS =
                            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

                    private final ArrayDeque<Pending> queue = new ArrayDeque<>();
                    private boolean draining;

                    // One batch in flight: the drain runs until the queue is empty, then the next append starts a new one.
                    private void drain() {
                        while (true) {
                            List<Pending> batch = new ArrayList<>();
                            synchronized (queue) {
                                while (batch.size() < Store.APPEND_BATCH && !queue.isEmpty()) {
                                    Pending next = queue.poll();
                                    if (!next.result().isDone()) {
                                        batch.add(next);
                                    }
                                }
                                if (batch.isEmpty() && queue.isEmpty()) {
                                    draining = false;
                                    return;
                                }
                            }
                            if (!batch.isEmpty()) {
                                commit(batch);
                            }
                        }
                    }

                    @SuppressWarnings("unchecked")
                    private void commit(List<Pending> batch) {
                        List<Object> items = new ArrayList<>();
                        for (Pending pending : batch) {
                            items.add(pending.item());
                        }
                        List<Object> results;
                        try (Connection connection = dataSource.getConnection()) {
                            try {
                                connection.setNetworkTimeout(Runnable::run, (int) Store.WRITE_DEADLINE_MS);
                                connection.setAutoCommit(false);
                                try (PreparedStatement statement =
                                        connection.prepareStatement("SELECT eventstore_append_batch(?::jsonb, ?)")) {
                                    statement.setString(1, objectMapper.writeValueAsString(items));
                                    statement.setLong(2, APPEND_LOCK);
                                    try (ResultSet rows = statement.executeQuery()) {
                                        rows.next();
                                        results = objectMapper.readValue(rows.getString(1), List.class);
                                    }
                                }
                                connection.commit();
                            } catch (SQLException e) {
                                rollback(connection);
                                fail(batch, failed("failed to append events", e));
                                return;
                            }
                        } catch (SQLException e) {
                            fail(batch, failed("failed to obtain a connection", e));
                            return;
                        } catch (RuntimeException e) {
                            fail(batch, e);
                            return;
                        }
                        signalAppend();
                        for (int i = 0; i < batch.size(); i++) {
                            Pending pending = batch.get(i);
                            Map<String, Object> result = (Map<String, Object>) results.get(i);
                            if (result.get("events") instanceof List<?> written) {
                                pending.result().complete(events(pending.candidates(), (List<Map<String, Object>>) written));
                            } else {
                                pending.result().completeExceptionally(refused(result));
                            }
                        }
                    }

                    private static void rollback(Connection connection) {
                        try {
                            connection.rollback();
                        } catch (SQLException closed) {
                            // the connection is gone; the transaction ended with it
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
                        try (Connection connection = dataSource.getConnection()) {
                            read(connection, subject, options, eventConsumer);
                        } catch (SQLException e) {
                            throw failed("failed to read events", e);
                        }
                    }

                    /**
                     * Streams matching events, then waits for later ones until the calling thread is interrupted -
                     * the blocking contract {@code EventHandlingProcessor} drives.
                     */
                    @Override
                    public void observe(String subject, Set<Option> options, Consumer<Event> eventConsumer) {
                        Long cursor = lowerBound(options);
                        Set<Option> base = new LinkedHashSet<>();
                        for (Option option : options) {
                            if (!(option instanceof Option.LowerBoundInclusive)
                                    && !(option instanceof Option.LowerBoundExclusive)) {
                                base.add(option);
                            }
                        }

                        try {
                            while (true) {
                                Set<Option> current = new LinkedHashSet<>(base);
                                if (cursor != null) {
                                    current.add(new Option.LowerBoundExclusive(String.valueOf(cursor)));
                                }

                                long seen = appendCount();
                                List<Event> batch = new ArrayList<>();
                                read(subject, current, batch::add);
                                for (Event event : batch) {
                                    eventConsumer.accept(event);
                                    cursor = Long.parseLong(event.id());
                                }

                                if (batch.isEmpty()) {
                                    awaitAppend(seen);
                                }
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new ClientException.InterruptedException("observation interrupted", e);
                        }
                    }

                    // This process's appends wake the feeds at once; the poll interval only bounds the wait for appends by others.
                    private void signalAppend() {
                        synchronized (appended) {
                            appends++;
                            appended.notifyAll();
                        }
                    }

                    private long appendCount() {
                        synchronized (appended) {
                            return appends;
                        }
                    }

                    private void awaitAppend(long seen) throws InterruptedException {
                        synchronized (appended) {
                            if (appends == seen) {
                                appended.wait(pollInterval.toMillis());
                            }
                        }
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

                    private static Long lowerBound(Set<Option> options) {
                        for (Option option : options) {
                            if (option instanceof Option.LowerBoundExclusive bound) {
                                return Long.parseLong(bound.id());
                            }
                            if (option instanceof Option.LowerBoundInclusive bound) {
                                return Long.parseLong(bound.id()) - 1;
                            }
                        }
                        return null;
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
        return Bootstrap.readme(appName, domain)
                .replace(
                        "[EventSourcingDB](https://www.eventsourcingdb.io/), with MongoDB read models.",
                        "PostgreSQL as the event store, with MongoDB read models.")
                .replace(
                        "generators, so all of them can run against one store.",
                        "generators. The event log lives in the `eventstore` table, which keeps a real per-subject"
                                + " `playhead`.");
    }
}
