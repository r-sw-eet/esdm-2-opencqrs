package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/** The constants and bounds of the family contract, as a generated app has them. */
class SettingsTest {

    private static final Map<String, Object> SHARED = Map.ofEntries(
            Map.entry("support.Failure.DETERMINISTIC_ATTEMPTS", 3), Map.entry("support.Failure.INITIAL_DELAY_MS", 500),
            Map.entry("support.Failure.MAX_DELAY_MS", 30_000), Map.entry("support.Failure.CAUSE_DEPTH", 32),
            Map.entry("support.Failure.UNREADABLE_ERROR", "unreadable error"), Map.entry("support.Registry.DEGRADED_AFTER_MS", 300_000),
            Map.entry("support.Registry.HALTED_LIST_CAP", 100), Map.entry("support.Write.MUTATE_ATTEMPTS", 3),
            Map.entry("support.Write.BOUNDARY_ATTEMPTS", 16), Map.entry("support.Write.BOUNDARY_PAUSE_MS", 25),
            Map.entry("support.Write.BOUNDARY_MAX_PAUSE_MS", 1_000), Map.entry("support.Write.MAX_ID_LENGTH", 200),
            Map.entry("support.Subscription.IN_FLIGHT", 16), Map.entry("support.Subscription.WINDOW", 1_024),
            Map.entry("support.Subscription.WINDOW_BYTES", 67_108_864), Map.entry("support.Subscription.STOP_DEADLINE_MS", 8_000),
            Map.entry("support.Subscription.SAVE_EVERY_MS", 100), Map.entry("support.Subscription.RELEASE_POLL_MS", 1_000),
            Map.entry("support.Heartbeat.HEARTBEAT_EVERY_MS", 5_000), Map.entry("support.Ops.HEARTBEAT_STALE_MS", 30_000),
            Map.entry("config.HealthController.HEALTH_READ_DEADLINE_MS", 2_000), Map.entry("config.ReadStoreConfiguration.MONGO_POOL", 100),
            Map.entry("support.ProcessEngine.COMMIT_RACES", 16), Map.entry("support.ProcessEngine.TICK_MS", 250),
            Map.entry("support.ProcessEngine.MAX_DISPATCHES", 8), Map.entry("support.External.HANDLER_ROUNDS", 2),
            Map.entry("support.External.HANDLER_ROUND_PAUSE_MS", 1_000), Map.entry("support.External.OUTBOUND_TIMEOUT_MS", 10_000),
            Map.entry("support.Text.FOLDED_LIMIT", 50_000), Map.entry("support.QueryEngine.FACTOR_LIMIT", 200_000),
            Map.entry("support.Telemetry.EXPORT_INTERVAL_MS", 10_000), Map.entry("support.Worker.EXIT_CONFIG", 78),
            Map.entry("support.Roles.EXIT_USAGE", 64), Map.entry("support.Body.MAX_BODY_BYTES", 1_048_576),
            Map.entry("support.Heartbeat.WORKER_BEAT_EVERY_MS", 10_000), Map.entry("support.Heartbeat.WORKER_BEAT_STALE_MS", 60_000),
            Map.entry("config.ReadStoreConfiguration.READ_STORE_DEADLINE_MS", 5_000), Map.entry("support.External.LOGGED_ANSWER_CHARS", 2_000));
    private static final Map<String, Object> EVENTSOURCINGDB = Map.of("support.Store.STALL_MS", 10_000, "support.Store.WRITE_DEADLINE_MS", 20_000);
    private static final Map<String, Object> POSTGRES = Map.ofEntries(
            Map.entry("support.Store.READ_DEADLINE_MS", 10_000), Map.entry("support.Store.WRITE_DEADLINE_MS", 20_000),
            Map.entry("support.Store.PG_CONNECT_TIMEOUT_MS", 5_000), Map.entry("support.Store.FEED_PAGE", 100),
            Map.entry("support.Store.FEED_PAGE_BYTES", 8_388_608), Map.entry("support.Store.POLL_INTERVAL_MS", 2_000),
            Map.entry("support.Store.APPEND_BATCH", 32), Map.entry("support.Store.APPEND_LOCK", 4_711), Map.entry("support.Store.SCHEMA_LOCK", 4_712),
            Map.entry("support.Store.COMMAND_POOL", 10), Map.entry("support.Store.FEED_POOL", 3));

    private static Map<String, Object> compose(boolean postgres) {
        return Vectors.object(Vectors.object(new Yaml().load(Generated.library(postgres ? new OpenCqrsPostgresAdapter() : new OpenCqrsAdapter()).get("compose.yaml"))).get("services"));
    }

    // blueprint-test: S4.constants-have-their-values
    @Test
    void constantsHaveTheirValues() {
        for (boolean postgres : VectorsTest.TARGETS) {
            Map<String, Object> expected = new TreeMap<>(SHARED);
            expected.putAll(postgres ? POSTGRES : EVENTSOURCINGDB);
            Object read = GeneratedApp.of("library", postgres).ask(Map.of(), Map.of("names", List.copyOf(expected.keySet())), """
                    Map<String, Object> out = new TreeMap<>();
                    for (Object name : (List<?>) input.get("names")) {
                        String path = (String) name;
                        int dot = path.lastIndexOf('.');
                        try {
                            var field = Class.forName("app.library." + path.substring(0, dot)).getDeclaredField(path.substring(dot + 1));
                            field.setAccessible(true);
                            out.put(path, field.get(null));
                        } catch (ReflectiveOperationException missing) {
                            out.put(path, "missing");
                        }
                    }
                    return out;""");
            assertThat(Vectors.canonical(read)).isEqualTo(Vectors.canonical(expected));
            compose(postgres).forEach((service, value) -> {
                Map<String, Object> settings = Vectors.object(value);
                assertThat(Vectors.object(settings.get("healthcheck"))).as(service).containsEntry("interval", "30s").containsEntry("timeout", "5s")
                        .containsEntry("retries", 3).containsEntry("start_period", "120s").containsEntry("start_interval", "1s");
                if (List.of("api", "worker").contains(service)) {
                    assertThat(settings).containsEntry("cpus", "2").containsEntry("mem_limit", "1g");
                    assertThat(Vectors.object(settings.get("environment"))).containsEntry("MONGO_DB", "app");
                }
            });
        }
    }

    // blueprint-test: S4.api-healthcheck-needs-200
    @Test
    void apiHealthcheckNeeds200() throws IOException, InterruptedException {
        for (boolean postgres : VectorsTest.TARGETS) {
            List<?> test = (List<?>) Vectors.object(Vectors.object(compose(postgres).get("api")).get("healthcheck")).get("test");
            assertThat(test.getFirst()).isEqualTo("CMD");
            int[] status = {200};
            int port;
            try (StandIn api = StandIn.answering(request -> StandIn.Reply.of(status[0], "{}"))) {
                port = api.port();
                assertThat(exit(test, port)).isZero();
                status[0] = 503;
                assertThat(exit(test, port)).isNotZero();
                assertThat(api.paths()).containsOnly("/health");
            }
            assertThat(exit(test, port)).isNotZero();
        }
    }

    private static int exit(List<?> test, int port) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(test.stream().skip(1).map(part -> String.valueOf(part).replace(":8080", ":" + port)).toList());
        return new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
    }

    // blueprint-test: R5-2.mongo-bounds-are-set
    @Test
    void mongoBoundsAreSet() {
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.answers(GeneratedApp.of("library", postgres), Map.of(), Map.of(), "[100, 5000, 30000, 10000, 10000, 5000]", """
                    var settings = com.mongodb.MongoClientSettings.builder();
                    new app.library.config.ReadStoreConfiguration().readStorePool().customize(settings);
                    var built = settings.build();
                    var pool = built.getConnectionPoolSettings();
                    var sockets = built.getSocketSettings();
                    return List.of(pool.getMaxSize(), pool.getMaxWaitTime(TimeUnit.MILLISECONDS), pool.getMaxConnectionLifeTime(TimeUnit.MILLISECONDS),
                            sockets.getConnectTimeout(TimeUnit.MILLISECONDS), sockets.getReadTimeout(TimeUnit.MILLISECONDS),
                            built.getClusterSettings().getServerSelectionTimeout(TimeUnit.MILLISECONDS));""");
        }
    }

    // blueprint-test: S4.memos-are-bounded-and-cleared-whole
    @Test
    void memosAreBoundedAndClearedWhole() {
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.answers(GeneratedApp.of("library", postgres), Map.of(), Map.of(), "[[50000, 1, true, true, 2], [0, 200000, 1, 1, true, 2]]", """
                    for (int i = 0; i < Text.FOLDED_LIMIT; i++) {
                        Text.sortCopy("\\u00d6l " + i);
                    }
                    List<Object> sort = new ArrayList<>(List.of(Text.FOLDED.size()));
                    String last = "\\u00d6l " + Text.FOLDED_LIMIT;
                    boolean same = Text.sortCopy(last).equals(Text.foldForSort(last));
                    sort.addAll(List.of(Text.FOLDED.size(), same, Text.sortCopy("\\u00d6l 0").equals(Text.foldForSort("\\u00d6l 0")), Text.FOLDED.size()));

                    // Every measurement asks the synonyms once.
                    AtomicInteger measured = new AtomicInteger();
                    Map<String, Set<String>> synonyms = new HashMap<>() {
                        private static final long serialVersionUID = 1L;

                        @Override
                        public Set<String> getOrDefault(Object word, Set<String> otherwise) {
                            measured.incrementAndGet();
                            return otherwise;
                        }
                    };
                    var search = new QueryEngine.Search(List.of(), 3, 4, 8, false, synonyms, false, List.of(), null, null);
                    var memo = QueryEngine.factors(search);
                    java.util.function.Function<String, Double> factor = stored -> memo.factor(memo.of("hammerwerk"), "hammerwerk", stored);
                    double first = factor.apply("hammerwerke");
                    int before = measured.get();
                    factor.apply("hammerwerke");
                    List<Object> factors = new ArrayList<>(List.of(measured.get() - before));
                    for (int i = 1; i < QueryEngine.FACTOR_LIMIT; i++) {
                        factor.apply("wort" + i);
                    }
                    factors.add(memo.size());
                    factor.apply("wort" + QueryEngine.FACTOR_LIMIT);
                    factors.add(memo.size());
                    before = measured.get();
                    double again = factor.apply("hammerwerke");
                    factors.addAll(List.of(measured.get() - before, again == first && again == 0.5, memo.size()));
                    return List.of(sort, factors);""");
        }
    }

    // blueprint-test: S5.independent-reads-run-together
    @Test
    void independentReadsRunTogether() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres); BrokenWire wire = BrokenWire.relay(stores.env().get("MONGO_URL"))) {
                Map<String, String> env = stores.env();
                env.put("MONGO_URL", "mongodb://127.0.0.1:" + wire.port() + "/?directConnection=true");
                Drivers.answers(GeneratedApp.of("search", postgres), env, Map.of("delay", (java.util.function.Consumer<Long>) millis -> wire.delay = millis),
                        "[[1, true], [1, true], [1, true]]", """
                                listed(1, "c1", "name", "Hammerwerk Eins", "lat", 51.1);
                                List<Object> out = new ArrayList<>();
                                Map<String, Integer> most = new java.util.LinkedHashMap<>();
                                most.put("q=hammerwerk&districts=ML", 3);
                                most.put("sort=distance&near=51,7&districts=ML", 2);
                                most.put("districts=ML", 1);
                                for (Map.Entry<String, Integer> each : most.entrySet()) {
                                    find(each.getKey());
                                    ((java.util.function.Consumer<Long>) input.get("delay")).accept(200L);
                                    // A read that opens its connection first would look like a later step.
                                    try (var open = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                                        for (int n = 0; n < 8; n++) {
                                            open.submit(() -> rows().find().first());
                                        }
                                    }
                                    TIMES.clear();
                                    int found = items(find(each.getKey())).size();
                                    int steps = steps();
                                    ((java.util.function.Consumer<Long>) input.get("delay")).accept(0L);
                                    out.add(List.of(found, steps <= each.getValue() ? (Object) true : steps));
                                }
                                return out;""", "Companies");
            }
        }
    }
}
