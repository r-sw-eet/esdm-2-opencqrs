package io.github.rsweet.esdm2opencqrs.conformance;

import io.github.rsweet.esdm2opencqrs.adapter.Adapter;
import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import io.github.rsweet.esdm2opencqrs.model.Raw;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import io.github.rsweet.esdm2opencqrs.model.Yamls;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * The native C4 runner (conformance README, "Runner contract"): generate this repo's target from the
 * canonical model, boot the emitted compose stack, execute the scenario, normalize the observations
 * and compare them against the recorded golden answers.
 */
public final class ConformanceRunner {

    private static final Duration BOOT_TIMEOUT = Duration.ofSeconds(300);
    private static final Duration CONVERGE_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration POLL_TIMEOUT = Duration.ofSeconds(45);
    static final Duration QUIET = Duration.ofSeconds(5);
    private static final Duration POLL = Duration.ofSeconds(1);

    private final Adapter adapter;
    private final Path extensionsDir;
    private final int port;
    private final boolean keepStack;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public ConformanceRunner(Adapter adapter, Path extensionsDir, int port, boolean keepStack) {
        this.adapter = adapter;
        this.extensionsDir = extensionsDir;
        this.port = port;
        this.keepStack = keepStack;
    }

    public int run(String app) throws Exception {
        Path conformance = extensionsDir.resolve("conformance");
        Path scenarioPath = conformance.resolve("scenarios/" + app + ".yaml");
        if (!Files.isRegularFile(scenarioPath)) {
            System.err.println("[ERROR] No such scenario: " + scenarioPath);
            return 1;
        }

        Map<String, Object> scenario = Raw.record(Yamls.newYaml().load(Files.readString(scenarioPath)));
        String target = adapter.slug();
        List<Object> targets = Raw.list(scenario.get("targets"));
        if (!targets.contains(target)) {
            System.out.println("skip: scenario \"" + app + "\" does not list target \"" + target + "\"");
            return 0;
        }

        // The scenario's model path is workspace-relative and canonical - never the local copy.
        Path workspace = extensionsDir.toAbsolutePath().normalize().getParent();
        Path modelDir = workspace.resolve(Raw.string(scenario.get("model"), ""));
        if (!Files.isDirectory(modelDir)) {
            System.err.println("[ERROR] Canonical model not found: " + modelDir);
            return 1;
        }

        Path stackDir = Files.createTempDirectory("esdm-c4-" + app + "-");
        System.out.println("\nC4 " + app + " [" + target + "] on port " + port);
        System.out.println("  model  " + modelDir);
        System.out.println("  stack  " + stackDir);

        Model model = ModelFactory.create(DocumentLoader.loadDirectory(modelDir));
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("appName", app);
        options.put("basePackage", "app." + app.replace("-", ""));
        Path wiringDir = scenario.containsKey("wiring")
                ? workspace.resolve(Raw.string(scenario.get("wiring"), ""))
                : modelDir.resolveSibling("external-systems");
        Wiring wiring = Wiring.load(wiringDir);
        options.put("wiring", wiring);
        sortedQueries = sortedQueries(model);
        GeneratedProject project = adapter.generate(model, options);
        project.writeTo(stackDir);
        Files.writeString(
                stackDir.resolve("compose.override.yaml"),
                composeOverride(project.files().get("compose.yaml"), wiring),
                StandardCharsets.UTF_8);

        overlayLocalArtifacts(stackDir);

        String projectName = "c4-" + target + "-" + app;
        mock = wiring.isEmpty() ? null : MockSystems.start(port + 9, wiring);
        try {
            // A run killed before its teardown leaves this project's volumes; their rows would leak in.
            compose(stackDir, projectName, "down", "-v", "--remove-orphans");
            compose(stackDir, projectName, "up", "-d", "--build");
            if (!waitForCatalog()) {
                System.err.println("[ERROR] api did not become ready within " + BOOT_TIMEOUT.toSeconds() + "s");
                dumpLogs(stackDir, projectName);
                return 1;
            }

            Map<String, String> captures = new LinkedHashMap<>();
            List<Map<String, Object>> records = new ArrayList<>();
            records.addAll(runSteps(Raw.list(scenario.get("steps")), captures));
            records.addAll(runCheckpoints(Raw.list(scenario.get("checkpoints")), captures));

            return verdict(conformance, app, target, normalize(records, captures));
        } finally {
            if (mock != null) {
                mock.stop();
            }
            if (keepStack) {
                System.out.println("  (stack left running: docker compose -p " + projectName + " down -v --remove-orphans)");
            } else {
                compose(stackDir, projectName, "down", "-v", "--remove-orphans", "--rmi", "local");
                // The app image carries its own tag (one image for both roles), which --rmi local keeps.
                new ProcessBuilder("docker", "image", "rm", "-f", projectName + "-app").redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor(2, TimeUnit.MINUTES);
            }
        }
    }

    private Set<String> sortedQueries = Set.of();
    private MockSystems mock;
    private int expectationFailures;

    /** The failures of one run: its observations against the app's golden answers, plus missed expectations. */
    int verdict(Path conformance, String app, String target, List<Map<String, Object>> normalized) throws IOException {
        Path goldenPath = conformance.resolve("golden/" + app + ".observations.json");
        if (!Files.isRegularFile(goldenPath)) {
            return record(app, target, normalized);
        }
        Map<String, Object> golden = Raw.record(Yamls.newYaml().load(Files.readString(goldenPath)));
        Map<String, Object> registry = Raw.record(
                Yamls.newYaml().load(Files.readString(conformance.resolve("registry.yaml"))));

        return new Differ(registry, target).report(normalized, golden) + expectationFailures;
    }

    /**
     * No golden yet: nothing was compared, so the run fails. The normalized observations are written
     * next to the build for a check by hand against the spec; only the oracle lane records a golden file.
     */
    private int record(String app, String target, List<Map<String, Object>> normalized) throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("steps", normalized.stream().filter(r -> r.containsKey("step")).toList());
        out.put("checkpoints", normalized.stream().filter(r -> r.containsKey("checkpoint")).toList());
        Path path = Path.of("build", "c4", app + "." + target + ".observations.json").toAbsolutePath();
        Files.createDirectories(path.getParent());
        Files.writeString(path, io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Json.write(out), StandardCharsets.UTF_8);
        System.out.println("\n[RECORDED] no golden for " + app + ": " + normalized.size()
                + " records written to " + path + " (not compared; "
                + expectationFailures + " scenario expectations missed).");
        System.out.println("[FAIL] " + app + " has no golden answers: nothing was compared.");
        return 1 + expectationFailures;
    }

    /** Queries that declare {@code sort} keep the order of {@code items} (0008 section 7). */
    private static Set<String> sortedQueries(Model model) {
        Set<String> out = new java.util.HashSet<>();
        for (var context : model.boundedContexts()) {
            for (var query : context.queries()) {
                if (Raw.record(query.rawParameters().get("properties")).containsKey("sort")) {
                    out.add(context.name() + "/" + query.name());
                }
            }
        }
        return out;
    }

    /**
     * Publish only the api service, on a host port that cannot collide with dev stacks or other
     * runners. The store services differ per target, so they are read back off the emitted compose.
     */
    private String composeOverride(String compose, Wiring wiring) {
        StringBuilder override = new StringBuilder("services:\n");
        for (String service : serviceNames(compose)) {
            override.append("  ").append(service).append(":\n");
            if (service.equals("api")) {
                // Only the lane's port: the emitted 8080 would collide with another stack on this host.
                override.append("    ports: !override\n      - \"").append(port).append(":8080\"\n");
            } else {
                override.append("    ports: !reset []\n");
            }
            if (!wiring.isEmpty() && appServices(compose).contains(service)) {
                // Every role of the app reaches the runner's mock systems on the host (0010 section 5).
                override.append("    extra_hosts:\n      - \"host.docker.internal:host-gateway\"\n");
                override.append("    environment:\n");
                for (String variable : wiring.environment(MockSystems.SECRET, "http://host.docker.internal:" + (port + 9))) {
                    int equals = variable.indexOf('=');
                    override.append("      ").append(variable, 0, equals).append(": \"").append(variable.substring(equals + 1))
                            .append("\"\n");
                }
            }
        }
        return override.toString();
    }

    /** The services built from the app's own image: the api and, where roles are split, the worker. */
    private static List<String> appServices(String compose) {
        Map<String, Object> services = Raw.record(Raw.record(Yamls.newYaml().load(compose)).get("services"));
        return services.entrySet().stream()
                .filter(entry -> entry.getValue() instanceof Map<?, ?> service && service.containsKey("build"))
                .map(Map.Entry::getKey)
                .toList();
    }

    /**
     * A target may depend on an OpenCQRS build that is not published yet (the PostgreSQL prototype
     * does). Its emitted Dockerfile overlays {@code .m2-overlay/} onto the builder's local
     * repository; fill it from this machine's, so the image can resolve those artifacts.
     */
    private static void overlayLocalArtifacts(Path stackDir) throws IOException {
        Path overlay = stackDir.resolve(".m2-overlay");
        if (!Files.isDirectory(overlay)) {
            return;
        }
        Path source = Path.of(System.getProperty("user.home"), ".m2", "repository", "com", "opencqrs");
        if (!Files.isDirectory(source)) {
            return;
        }

        Path destination = overlay.resolve("com/opencqrs");
        try (var paths = Files.walk(source)) {
            for (Path path : paths.toList()) {
                Path target = destination.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        System.out.println("  overlay " + destination);
    }

    private static List<String> serviceNames(String compose) {
        Map<String, Object> parsed = Raw.record(Yamls.newYaml().load(compose));
        return List.copyOf(Raw.record(parsed.get("services")).keySet());
    }

    private List<Map<String, Object>> runSteps(List<Object> steps, Map<String, String> captures) throws Exception {
        List<Map<String, Object>> records = new ArrayList<>();
        for (Object rawStep : steps) {
            Map<String, Object> step = Raw.record(rawStep);
            String name = Raw.string(step.get("name"), "");

            if (step.containsKey("post")) {
                String path = resolve(Raw.string(step.get("post"), ""), captures);
                Object body = resolvePlaceholders(Raw.record(step.get("body")), captures);
                HttpResponse<String> response = post(path, Observations.canonical(body));
                Object parsed = parse(response.body());

                // A step without `capture` still mints a target-specific id; it is masked under the
                // step's own name (the oracle's rule), or no golden could hold it.
                if (parsed instanceof Map<?, ?> map && map.get("id") instanceof String value) {
                    if (step.containsKey("capture")) {
                        captures.put(Raw.string(step.get("capture"), ""), value);
                    } else if (!captures.containsValue(value)) {
                        captures.put(name, value);
                    }
                }
                records.add(record("step", name, "POST " + Raw.string(step.get("post"), ""), response.statusCode(), parsed));
            } else if (step.containsKey("get")) {
                String raw = Raw.string(step.get("get"), "");
                String path = resolve(raw, captures);
                HttpResponse<String> response = get(path);
                Object parsed = parse(response.body());

                // A policy fires asynchronously, so a step may have to wait for its rows to land.
                if (Raw.bool(step.getOrDefault("poll", false))) {
                    long minRows = Long.parseLong(Raw.string(step.get("min_rows"), "1"));
                    long timeout = Long.parseLong(
                            Raw.string(step.get("poll_timeout"), String.valueOf(POLL_TIMEOUT.toSeconds())));
                    long deadline = System.nanoTime() + Duration.ofSeconds(timeout).toNanos();
                    while (rowCount(parsed) < minRows && System.nanoTime() < deadline) {
                        TimeUnit.SECONDS.sleep(1);
                        response = get(path);
                        parsed = parse(response.body());
                    }
                }

                if (step.containsKey("capture")) {
                    captureFromRows(step, parsed, captures);
                }
                records.add(record("step", name, "GET " + raw, response.statusCode(), parsed));
            }
        }
        return records;
    }

    private static int rowCount(Object parsed) {
        return rows(parsed) instanceof List<?> rows ? rows.size() : 0;
    }

    /** The rows of a list answer: a bare array, or the {@code items} of the 0008 envelope. */
    private static Object rows(Object parsed) {
        return parsed instanceof Map<?, ?> envelope && envelope.get("items") instanceof List<?> items ? items : parsed;
    }

    private void captureFromRows(Map<String, Object> step, Object parsed, Map<String, String> captures) {
        if (!(rows(parsed) instanceof List<?> rows)) {
            return;
        }
        String field = Raw.string(step.get("capture_field"), "id");
        List<Object> sorted = new ArrayList<>(rows);
        sorted.sort((left, right) -> Observations.canonical(left).compareTo(Observations.canonical(right)));
        for (Object row : sorted) {
            Object value = Raw.record(row).get(field);
            if (value instanceof String candidate && !captures.containsValue(candidate)) {
                captures.put(Raw.string(step.get("capture"), ""), candidate);
                return;
            }
        }
    }

    /** Poll every checkpoint until two consecutive identical reads, then record it. */
    List<Map<String, Object>> runCheckpoints(List<Object> checkpoints, Map<String, String> captures)
            throws Exception {
        List<Map<String, Object>> records = new ArrayList<>();
        List<Map<String, Object>> reads = new ArrayList<>();
        for (Object rawCheckpoint : checkpoints) {
            Map<String, Object> checkpoint = Raw.record(rawCheckpoint);
            if (!checkpoint.containsKey("post")) {
                reads.add(checkpoint);
                continue;
            }
            records.addAll(settle(reads, captures));
            reads.clear();

            // A posting checkpoint fires once: repeating it would send the call again.
            String name = Raw.string(checkpoint.get("name"), "");
            String raw = Raw.string(checkpoint.get("post"), "");
            String body = Observations.canonical(resolvePlaceholders(Raw.record(checkpoint.get("body")), captures));
            Map<String, String> headers = new LinkedHashMap<>();
            if (checkpoint.containsKey("signed")) {
                headers.put("X-Signature", Raw.bool(checkpoint.get("signed"))
                        ? MockSystems.sign(body, MockSystems.SECRET)
                        : MockSystems.sign(body, "not-the-secret"));
            }
            HttpResponse<String> response = post(resolve(raw, captures), body, headers);
            expect(name, checkpoint, response.statusCode(), parse(response.body()));
            records.add(record("checkpoint", name, "POST " + raw, response.statusCode(), parse(response.body())));
        }
        records.addAll(settle(reads, captures));
        return records;
    }

    private record Reading(int status, Object body) {}

    /**
     * Re-reads a run of GET checkpoints as one snapshot until it has not changed for {@link #QUIET} and
     * every scenario expectation holds: a projection lagging past one poll must not settle half-built.
     */
    private List<Map<String, Object>> settle(List<Map<String, Object>> reads, Map<String, String> captures)
            throws Exception {
        if (reads.isEmpty()) {
            return List.of();
        }
        long deadline = System.nanoTime() + CONVERGE_TIMEOUT.toNanos();
        List<Reading> current = readAll(reads, captures);
        String snapshot = snapshot(current);
        long quietSince = System.nanoTime();
        while (System.nanoTime() - quietSince < QUIET.toNanos() || !satisfied(reads, current)) {
            if (System.nanoTime() >= deadline) {
                System.out.println("  WARN checkpoints did not settle within " + CONVERGE_TIMEOUT.toSeconds() + "s");
                break;
            }
            TimeUnit.MILLISECONDS.sleep(POLL.toMillis());
            current = readAll(reads, captures);
            String now = snapshot(current);
            if (!now.equals(snapshot)) {
                snapshot = now;
                quietSince = System.nanoTime();
            }
        }
        List<Map<String, Object>> records = new ArrayList<>();
        for (int i = 0; i < reads.size(); i++) {
            Map<String, Object> checkpoint = reads.get(i);
            String name = Raw.string(checkpoint.get("name"), "");
            Reading reading = current.get(i);
            expect(name, checkpoint, reading.status(), reading.body());
            records.add(record("checkpoint", name, "GET " + Raw.string(checkpoint.get("get"), ""), reading.status(), reading.body()));
        }
        return records;
    }

    private static String snapshot(List<Reading> readings) {
        StringBuilder out = new StringBuilder();
        for (Reading reading : readings) {
            out.append(reading.status()).append('|').append(Observations.canonical(reading.body())).append('\n');
        }
        return out.toString();
    }

    private List<Reading> readAll(List<Map<String, Object>> reads, Map<String, String> captures) throws Exception {
        List<Reading> out = new ArrayList<>();
        for (Map<String, Object> checkpoint : reads) {
            String raw = Raw.string(checkpoint.get("get"), "");
            if (raw.startsWith("mock/") && mock != null) {
                out.add(new Reading(200, mock.calls(raw.substring("mock/".length()))));
            } else {
                HttpResponse<String> response = get(resolve(raw, captures));
                out.add(new Reading(response.statusCode(), parse(response.body())));
            }
        }
        return out;
    }

    private static boolean satisfied(List<Map<String, Object>> reads, List<Reading> current) {
        for (int i = 0; i < reads.size(); i++) {
            if (miss(reads.get(i), current.get(i).status(), current.get(i).body()) != null) {
                return false;
            }
        }
        return true;
    }

    /** {@code expect}, {@code contains} and {@code count} are the scenario's own checks; a miss is reported. */
    private void expect(String name, Map<String, Object> checkpoint, int status, Object body) {
        String miss = miss(checkpoint, status, body);
        if (miss != null) {
            expectationFailures++;
            System.out.println("  EXPECTATION  " + name + ": " + miss);
        }
    }

    private static String miss(Map<String, Object> checkpoint, int status, Object body) {
        String miss = null;
        Object expected = checkpoint.get("expect");
        if (expected instanceof Number number && number.intValue() != status) {
            miss = "status " + status + ", expected " + number;
        } else if (expected instanceof Map<?, ?> fields) {
            Map<String, Object> got = Raw.record(body);
            for (Map.Entry<?, ?> field : fields.entrySet()) {
                if (!Observations.canonical(field.getValue()).equals(Observations.canonical(got.get(String.valueOf(field.getKey()))))) {
                    miss = field.getKey() + " = " + Observations.canonical(got.get(String.valueOf(field.getKey())))
                            + ", expected " + Observations.canonical(field.getValue());
                }
            }
        }
        // The record keeps the whole event window, as the oracle does; these probes only check it.
        if (checkpoint.containsKey("contains")) {
            String wanted = Raw.string(checkpoint.get("contains"), "");
            boolean present = Raw.list(body).stream()
                    .map(Raw::record)
                    .anyMatch(row -> Observations.eventLabel(Raw.string(row.get("event"), "")).equals(wanted));
            if (!present) {
                miss = "no " + wanted + " event";
            }
        }
        if (checkpoint.containsKey("count")) {
            long count = Raw.list(body).size();
            if (Long.parseLong(Raw.string(checkpoint.get("count"), "0")) != count) {
                miss = "count " + count + ", expected " + checkpoint.get("count");
            }
        }
        return miss;
    }

    /**
     * Normalization runs once at the end: masking needs the complete capture set, and the golden
     * files are byte-comparisons against exactly this shape.
     */
    private List<Map<String, Object>> normalize(List<Map<String, Object>> records, Map<String, String> captures) {
        List<Map<String, Object>> out = new ArrayList<>(records.size());
        for (Map<String, Object> record : records) {
            Map<String, Object> normalized = new LinkedHashMap<>(record);
            Object body = record.get("body");
            normalized.put(
                    "body",
                    "events".equals(record.get("checkpoint")) || "GET _dev/events".equals(record.get("endpoint"))
                            ? Observations.normalizeEventRows(body, captures)
                            : Observations.sortItems(
                                    Observations.sortIfList(Observations.camelizeKeys(Observations.mask(body, captures))),
                                    !sortedQueries.contains(queryOf(Raw.string(record.get("endpoint"), "")))));
            out.add(normalized);
        }
        return out;
    }

    /** {@code "GET listing/find-companies?sort=name"} -&gt; {@code "listing/find-companies"}. */
    private static String queryOf(String endpoint) {
        String path = endpoint.substring(endpoint.indexOf(' ') + 1);
        int question = path.indexOf('?');
        return question < 0 ? path : path.substring(0, question);
    }

    private Map<String, Object> record(String kind, String name, String endpoint, int status, Object body) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put(kind, name);
        record.put("endpoint", endpoint);
        record.put("status", status);
        record.put("body", body);
        return record;
    }

    // ---- http --------------------------------------------------------------

    private HttpResponse<String> post(String path, String body) throws IOException, InterruptedException {
        return post(path, body, Map.of());
    }

    private HttpResponse<String> post(String path, String body, Map<String, String> headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base() + "/" + path))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        headers.forEach(request::header);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(
                HttpRequest.newBuilder(URI.create(base() + "/" + path))
                        .timeout(Duration.ofSeconds(30))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private String base() {
        return "http://localhost:" + port;
    }

    private boolean waitForCatalog() throws InterruptedException {
        long deadline = System.nanoTime() + BOOT_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (get("_dev/catalog").statusCode() == 200) {
                    return true;
                }
            } catch (IOException ignored) {
                // not up yet
            }
            TimeUnit.SECONDS.sleep(2);
        }
        return false;
    }

    // ---- placeholders ------------------------------------------------------

    private String resolve(String value, Map<String, String> captures) {
        String out = value;
        for (Map.Entry<String, String> capture : captures.entrySet()) {
            out = out.replace("$" + capture.getKey(), capture.getValue());
        }
        return out;
    }

    private Object resolvePlaceholders(Object value, Map<String, String> captures) {
        return switch (value) {
            case String string -> resolve(string, captures);
            case Map<?, ?> map -> {
                Map<String, Object> out = new LinkedHashMap<>();
                map.forEach((key, entry) -> out.put(String.valueOf(key), resolvePlaceholders(entry, captures)));
                yield out;
            }
            case List<?> list -> list.stream().map(item -> resolvePlaceholders(item, captures)).toList();
            case null, default -> value;
        };
    }

    private Object parse(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return Yamls.newYaml().load(body);
        } catch (RuntimeException e) {
            return body;
        }
    }

    // ---- docker ------------------------------------------------------------

    private String compose(Path directory, String projectName, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(
                List.of("docker", "compose", "-p", projectName, "-f", "compose.yaml", "-f", "compose.override.yaml"));
        command.addAll(List.of(arguments));

        Process process = new ProcessBuilder(command)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(20, TimeUnit.MINUTES) || process.exitValue() != 0) {
            throw new IllegalStateException("docker compose " + String.join(" ", arguments) + " failed:\n" + output);
        }
        return output;
    }

    private void dumpLogs(Path directory, String projectName) {
        try {
            System.err.println(compose(directory, projectName, "ps", "-a"));
            System.err.println(compose(directory, projectName, "logs", "--tail", "60"));
        } catch (Exception e) {
            System.err.println("  (could not read compose logs: " + e.getMessage() + ")");
        }
    }
}
