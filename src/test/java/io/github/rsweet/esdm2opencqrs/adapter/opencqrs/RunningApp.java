package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** One process of a generated app: its output, its exit code and its HTTP port. */
final class RunningApp implements AutoCloseable {

    /** An HTTP answer with its body as JSON, or as text when it is none. */
    record Answer(int status, Object body, HttpResponse<String> raw) {

        @SuppressWarnings("unchecked")
        Map<String, Object> object() {
            return (Map<String, Object>) body;
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> details() {
            return (Map<String, Object>) object().get("details");
        }

        String errorCode() {
            return (String) details().get("errorCode");
        }
    }

    /** A process that ended: its exit code and what it wrote. */
    record Ended(int code, String out, String err) {

        Object json() {
            return Family.JSON.readValue(out, Object.class);
        }
    }

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();

    private final Process process;
    private final StringBuffer out = new StringBuffer();
    private final StringBuffer err = new StringBuffer();
    private final List<Thread> readers = new ArrayList<>();
    final int port;

    private RunningApp(Process process, int port) {
        this.process = process;
        this.port = port;
        readers.add(read(process.getInputStream(), out));
        readers.add(read(process.getErrorStream(), err));
    }

    static RunningApp start(GeneratedApp app, Map<String, String> env, String... arguments) {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx512m", "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1", "-cp", app.classpath(), app.basePackage + ".Application"));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).directory(app.directory.toFile());
        builder.environment().remove("APP_ROLE");
        int port = Containers.freePort();
        builder.environment().put("HTTP_PORT", String.valueOf(port));
        builder.environment().put("OPS_HEARTBEAT", app.directory.resolve("alive-" + port).toString());
        builder.environment().putAll(env);
        try {
            return new RunningApp(builder.start(), port);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Thread read(InputStream stream, StringBuffer into) {
        return Thread.ofVirtual().start(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                    into.append(line).append('\n');
                }
            } catch (IOException ended) {
                // the process is gone
            }
        });
    }

    String out() {
        return out.toString();
    }

    String err() {
        return err.toString();
    }

    String output() {
        return out + "" + err;
    }

    boolean alive() {
        return process.isAlive();
    }

    /** The exit code, once the process ended on its own. */
    int exit(int seconds) {
        try {
            if (!process.waitFor(seconds, TimeUnit.SECONDS)) {
                throw new AssertionError("still running after " + seconds + " s:\n" + output());
            }
            for (Thread reader : readers) {
                reader.join();
            }
            return process.exitValue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Waits until the app takes commands and queries. */
    RunningApp ready() {
        Wait.until(90, () -> "the app does not serve:\n" + output(), () -> {
            if (!process.isAlive()) {
                throw new AssertionError("the app ended with " + process.exitValue() + ":\n" + output());
            }
            try {
                return get("/health/ready").status() == 200;
            } catch (UncheckedIOException notYet) {
                return false;
            }
        });
        return this;
    }

    RunningApp serving() {
        Wait.until(90, () -> "the app does not serve:\n" + output(), () -> {
            if (!process.isAlive()) {
                throw new AssertionError("the app ended with " + process.exitValue() + ":\n" + output());
            }
            try {
                return get("/health").status() > 0;
            } catch (UncheckedIOException notYet) {
                return false;
            }
        });
        return this;
    }

    void awaitOutput(String text, int seconds) {
        Wait.until(seconds, () -> "no \"" + text + "\" in:\n" + output(), () -> output().contains(text));
    }

    Answer get(String path, String... headers) {
        return send(request(path, headers).GET().build());
    }

    Answer post(String path, Object body, String... headers) {
        return postText(path, Family.JSON.writeValueAsString(body), headers);
    }

    Answer postText(String path, String body, String... headers) {
        return send(request(path, headers).setHeader("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    Answer postBytes(String path, byte[] body, String... headers) {
        return send(request(path, headers).setHeader("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body)).build());
    }

    Answer send(String method, String path, String... headers) {
        return send(request(path, headers).method(method, HttpRequest.BodyPublishers.noBody()).build());
    }

    private HttpRequest.Builder request(String path, String... headers) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(60));
        if (headers.length > 0) {
            builder.headers(headers);
        }
        return builder;
    }

    private static Answer send(HttpRequest request) {
        try {
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            Object body;
            try {
                body = Family.JSON.readValue(response.body(), Object.class);
            } catch (RuntimeException text) {
                body = response.body();
            }
            return new Answer(response.statusCode(), body, response);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    long pid() {
        return process.pid();
    }

    void signal(String name) {
        Containers.run(List.of("kill", "-" + name, String.valueOf(process.pid())));
    }

    void kill() {
        process.destroyForcibly();
        try {
            process.waitFor(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        kill();
    }
}
