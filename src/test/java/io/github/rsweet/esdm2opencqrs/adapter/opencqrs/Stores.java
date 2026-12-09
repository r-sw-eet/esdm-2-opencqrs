package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** The stores of one live test: databases of its own on servers that the whole run shares. */
final class Stores implements AutoCloseable {

    private static final AtomicInteger NAMES = new AtomicInteger();
    private static String mongoUrl;
    private static String postgresUrl;
    private static MongoClient mongo;

    final boolean postgres;
    final String name;
    final MongoDatabase database;
    private final Map<String, String> env = new LinkedHashMap<>();
    private String esdbContainer;
    private String esdbUrl;
    private boolean readOnly;

    private Stores(boolean postgres, boolean events) {
        this.postgres = postgres;
        this.name = "t" + NAMES.incrementAndGet();
        database = mongoServer().getDatabase(name);
        env.put("MONGO_URL", mongoUrl);
        env.put("MONGO_DB", name);
        if (!events) {
            this.readOnly = true;
            return;
        }
        if (postgres) {
            try (Connection admin = admin("app"); Statement statement = admin.createStatement()) {
                statement.execute("CREATE DATABASE " + name);
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
            env.put("POSTGRES_URL", "jdbc:postgresql://127.0.0.1:" + port(postgresUrl) + "/" + name);
            env.put("POSTGRES_USER", "app");
            env.put("POSTGRES_PASSWORD", "app");
        } else {
            esdbContainer = Containers.PREFIX + "esdb-" + name;
            esdbUrl = Containers.esdb(esdbContainer, Containers.freePort());
            env.put("ESDB_URL", esdbUrl);
            env.put("ESDB_API_TOKEN", Containers.ESDB_TOKEN);
        }
    }

    static Stores fresh(boolean postgres) {
        return new Stores(postgres, true);
    }

    /** A copy of the PostgreSQL event store with an empty read store; nothing may be connected to the original. */
    Stores copy() {
        Stores copy = new Stores(true, false);
        copy.readOnly = false;
        try (Connection admin = admin("app"); Statement statement = admin.createStatement()) {
            statement.execute("CREATE DATABASE " + copy.name + " TEMPLATE " + name);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        copy.env.putAll(env);
        copy.env.put("MONGO_DB", copy.name);
        copy.env.put("POSTGRES_URL", env.get("POSTGRES_URL").replaceAll("[^/]+$", copy.name));
        return copy;
    }

    /** Stores an event as another process does, past the app and its connections. */
    void append(String subject, String type, Map<String, Object> payload) {
        Map<String, Object> event = Map.of("source", "https://rival", "subject", subject, "type", type,
                "data", Map.of("payload", payload, "nimbusMeta", Map.of("correlationid", "rival")));
        if (env.containsKey("POSTGRES_URL")) {
            try (Connection connection = sql(); var statement = connection.prepareStatement("SELECT eventstore_append_v1('[]', ?::jsonb)")) {
                statement.setString(1, Family.JSON.writeValueAsString(List.of(event)));
                statement.execute();
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
            return;
        }
        post("/api/v2/data/write-events", Map.of("events", List.of(event)));
    }

    /** The hash the event store keeps for an event. */
    String hash(String id) {
        if (env.containsKey("POSTGRES_URL")) {
            return rows("SELECT hash FROM eventstore WHERE id = " + id).getFirst().getFirst();
        }
        return call("QUERY", "/api/v2/data/read-events", Map.of("subject", "/", "options", Map.of("recursive", true))).lines().map(line -> Vectors.object(Family.JSON.readValue(line, Object.class)))
                .filter(line -> line.get("type").equals("event")).map(line -> Vectors.object(line.get("data"))).filter(event -> event.get("id").equals(id))
                .map(event -> (String) event.get("hash")).findFirst().orElse(null);
    }

    /** The {@code source} of every stored event. */
    List<String> sources() {
        if (env.containsKey("POSTGRES_URL")) {
            return rows("SELECT source FROM eventstore ORDER BY id").stream().map(List::getFirst).toList();
        }
        return call("QUERY", "/api/v2/data/read-events", Map.of("subject", "/", "options", Map.of("recursive", true))).lines().map(line -> Vectors.object(Family.JSON.readValue(line, Object.class)))
                .filter(line -> line.get("type").equals("event")).map(line -> (String) Vectors.object(line.get("data")).get("source")).toList();
    }

    /** One call of the EventSourcingDB API that writes. */
    String post(String path, Object body) {
        return call("POST", path, body);
    }

    private String call(String method, String path, Object body) {
        try {
            var answer = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(env.get("ESDB_URL") + path))
                    .header("Authorization", "Bearer " + env.get("ESDB_API_TOKEN")).header("Content-Type", "application/json")
                    .method(method, java.net.http.HttpRequest.BodyPublishers.ofString(Family.JSON.writeValueAsString(body))).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            if (answer.statusCode() != 200 || answer.body().startsWith("{\"type\":\"error\"")) {
                throw new IllegalStateException(answer.statusCode() + " " + answer.body());
            }
            return answer.body();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Runs statements on the PostgreSQL event store, outside the app. */
    void sql(String... statements) {
        try (Connection connection = sql(); Statement statement = connection.createStatement()) {
            for (String each : statements) {
                statement.execute(each);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The rows of a query as lists of texts. */
    List<List<String>> rows(String query) {
        try (Connection connection = sql(); Statement statement = connection.createStatement(); var found = statement.executeQuery(query)) {
            List<List<String>> rows = new java.util.ArrayList<>();
            while (found.next()) {
                List<String> row = new java.util.ArrayList<>();
                for (int i = 1; i <= found.getMetaData().getColumnCount(); i++) {
                    row.add(found.getString(i));
                }
                rows.add(row);
            }
            return rows;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Only a read store, for what never reaches the event store. */
    static Stores readStore(boolean postgres) {
        return new Stores(postgres, false);
    }

    static synchronized MongoClient mongoServer() {
        if (mongo == null) {
            String container = Containers.PREFIX + "mongo-shared";
            mongoUrl = Containers.mongo(container, Containers.freePort());
            mongo = MongoClients.create(mongoUrl);
            removeAtTheEnd(container);
        }
        return mongo;
    }

    static synchronized String postgresServer() {
        if (postgresUrl == null) {
            String container = Containers.PREFIX + "pg-shared";
            postgresUrl = Containers.postgres(container, Containers.freePort());
            removeAtTheEnd(container);
        }
        return postgresUrl;
    }

    static Connection admin(String database) throws SQLException {
        String url = postgresServer();
        return DriverManager.getConnection(url.substring(0, url.lastIndexOf('/') + 1) + database, "app", "app");
    }

    private static void removeAtTheEnd(String container) {
        java.lang.Runtime.getRuntime().addShutdownHook(new Thread(() -> Containers.remove(container)));
    }

    private static String port(String jdbcUrl) {
        return jdbcUrl.substring(jdbcUrl.lastIndexOf(':') + 1, jdbcUrl.lastIndexOf('/'));
    }

    /** The environment of an app on these stores. */
    Map<String, String> env() {
        return new LinkedHashMap<>(env);
    }

    /** A connection of the test to the event store database, outside the app's pools. */
    Connection sql() throws SQLException {
        return admin(name);
    }

    String esdbUrl() {
        return esdbUrl;
    }

    String esdbContainer() {
        return esdbContainer;
    }

    @Override
    public void close() {
        database.drop();
        if (readOnly) {
            return;
        }
        if (esdbContainer != null) {
            Containers.remove(esdbContainer);
            return;
        }
        try (Connection admin = admin("app"); Statement statement = admin.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
