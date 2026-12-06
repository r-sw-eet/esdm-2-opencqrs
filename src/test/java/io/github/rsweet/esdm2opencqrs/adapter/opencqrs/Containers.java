package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Real stores for the tests: one docker container per store, on a loopback port free at run time, removed afterwards. */
final class Containers {

    static final String ESDB_TOKEN = "test-token-for-the-runtime-tests-only";
    static final String ESDB_IMAGE = "thenativeweb/eventsourcingdb:1.3.0";
    static final String MONGO_IMAGE = "mongo:7";
    static final String POSTGRES_IMAGE = "postgres:17";

    private static final int FIRST_PORT = 20000;
    private static final Set<Integer> HANDED_OUT = new HashSet<>();
    private static final Random RANDOM = new Random();

    private Containers() {}

    static String run(List<String> command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String out = new String(process.getInputStream().readAllBytes());
            if (!process.waitFor(300, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IllegalStateException(String.join(" ", command) + " failed: " + out);
            }
            return out.strip();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static void remove(String name) {
        try {
            new ProcessBuilder("docker", "rm", "-f", "-v", name).redirectErrorStream(true).start().waitFor(60, TimeUnit.SECONDS);
        } catch (IOException | InterruptedException ignored) {
            // nothing to remove
        }
    }

    private static void start(String name, int port, int inner, String image, String... arguments) {
        remove(name);
        List<String> command = new ArrayList<>(List.of("docker", "run", "-d", "--name", name, "-p",
                "127.0.0.1:" + port + ":" + inner));
        int split = List.of(arguments).indexOf("--");
        List<String> env = split < 0 ? List.of() : List.of(arguments).subList(0, split);
        List<String> args = split < 0 ? List.of(arguments) : List.of(arguments).subList(split + 1, arguments.length);
        command.addAll(env);
        command.add(image);
        command.addAll(args);
        run(command);
    }

    static String esdb(String name, int port) {
        start(name, port, 3000, ESDB_IMAGE, "--", "run", "--api-token=" + ESDB_TOKEN, "--data-directory=/var/lib/esdb",
                "--http-enabled", "--https-enabled=false");
        String url = "http://127.0.0.1:" + port;
        await(() -> {
            HttpResponse<String> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(url + "/api/v1/ping"))
                    .timeout(Duration.ofSeconds(2)).build(), HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200;
        });
        return url;
    }

    static String mongo(String name, int port) {
        start(name, port, 27017, MONGO_IMAGE);
        String url = "mongodb://127.0.0.1:" + port;
        await(() -> {
            try (var client = com.mongodb.client.MongoClients.create(url + "/?serverSelectionTimeoutMS=1000")) {
                client.getDatabase("admin").runCommand(new org.bson.Document("ping", 1));
                return true;
            }
        });
        return url;
    }

    /** A MongoDB that requires credentials (user and password {@code app}); returns its URL without them. */
    static String securedMongo(String name, int port) {
        start(name, port, 27017, MONGO_IMAGE, "-e", "MONGO_INITDB_ROOT_USERNAME=app", "-e", "MONGO_INITDB_ROOT_PASSWORD=app", "--");
        String url = "mongodb://127.0.0.1:" + port;
        await(() -> {
            try (var client = com.mongodb.client.MongoClients.create("mongodb://app:app@127.0.0.1:" + port
                    + "/?serverSelectionTimeoutMS=1000")) {
                client.getDatabase("app").listCollectionNames().first();
                return true;
            }
        });
        return url;
    }

    /** Returns the JDBC URL of database {@code app}, user and password {@code app}. */
    static String postgres(String name, int port) {
        start(name, port, 5432, POSTGRES_IMAGE, "-e", "POSTGRES_DB=app", "-e", "POSTGRES_USER=app", "-e",
                "POSTGRES_PASSWORD=app", "--");
        String url = "jdbc:postgresql://127.0.0.1:" + port + "/app";
        await(() -> {
            try (var connection = java.sql.DriverManager.getConnection(url, "app", "app")) {
                return connection.isValid(2);
            }
        });
        return url;
    }

    static void stop(String name) {
        run(List.of("docker", "stop", "-t", "2", name));
    }

    static void restart(String name) {
        run(List.of("docker", "start", name));
    }

    interface Ready {
        boolean ready() throws Exception;
    }

    static void await(Ready ready) {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        Exception last = null;
        while (System.nanoTime() < until) {
            try {
                if (ready.ready()) {
                    return;
                }
            } catch (Exception e) {
                last = e;
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new IllegalStateException("store not ready in 120 s", last);
    }

    /** A free loopback port below the ephemeral range, so no outgoing connection takes it while a container is stopped. */
    static synchronized int freePort() {
        for (int tries = 0; tries < 1000; tries++) {
            int port = FIRST_PORT + RANDOM.nextInt(ephemeralStart() - FIRST_PORT);
            if (HANDED_OUT.contains(port)) {
                continue;
            }
            try (ServerSocket socket = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
                HANDED_OUT.add(port);
                return port;
            } catch (IOException taken) {
                // in use, try another
            }
        }
        throw new IllegalStateException("no free loopback port below the ephemeral range");
    }

    private static int ephemeralStart() {
        try {
            // readString trusts the size /proc reports and returns a truncated line; a line reader does not.
            String range = Files.readAllLines(Path.of("/proc/sys/net/ipv4/ip_local_port_range")).getFirst();
            int start = Integer.parseInt(range.strip().split("\\s+")[0]);
            return Math.max(start, FIRST_PORT + 1000);
        } catch (IOException | RuntimeException e) {
            return 32768;
        }
    }

    static boolean portOpen(int port) {
        try (Socket ignored = new Socket("127.0.0.1", port)) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }
}
