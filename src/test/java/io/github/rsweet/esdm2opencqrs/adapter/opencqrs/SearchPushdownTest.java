package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import org.bson.Document;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 0009 on the library catalog: a search narrows its candidates inside the store, scores each
 * candidate once, and answers exactly what a scan over every row answers.
 */
class SearchPushdownTest {

    private static final String SUPPORT = "app.library.support.";

    private static Map<String, String> files;
    private static InMemoryJava app;
    private static Object searchCatalog;
    private static Object search;

    @BeforeAll
    static void compileLibrary() {
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/library/model")));
        files = new OpenCqrsAdapter().generate(model, new LinkedHashMap<>(Map.of())).files();
        String controller = files.get("src/main/java/app/library/read/circulation/catalog/CatalogQueryController.java");
        String words = files.get("src/main/java/app/library/read/circulation/catalog/CatalogSearchWords.java");
        assertThat(controller).as("the catalog query controller").isNotNull();
        assertThat(words).as("the catalog search words callback").isNotNull();

        StringBuilder probe = new StringBuilder("package app.library.support;\npublic final class Probe {\n");
        Matcher spec = Pattern.compile("private static final QueryEngine\\.Spec (\\w+) = (new QueryEngine\\.Spec\\(.*?\\));\\n",
                Pattern.DOTALL).matcher(controller);
        while (spec.find()) {
            probe.append("    public static QueryEngine.Spec ").append(spec.group(1)).append("() { return ")
                    .append(spec.group(2)).append("; }\n");
        }
        Matcher constant = Pattern.compile("static final QueryEngine\\.Search SEARCH = (.*?);\\n", Pattern.DOTALL).matcher(words);
        assertThat(constant.find()).as("the search settings of the callback").isTrue();
        probe.append("    public static QueryEngine.Search search() { return ").append(constant.group(1)).append("; }\n");
        probe.append("}\n");

        Map<String, String> sources = new LinkedHashMap<>();
        sources.put(SUPPORT + "Probe", probe.toString());
        for (String name : List.of("QueryEngine", "Text", "Dyn", "MongoStore")) {
            sources.put(SUPPORT + name, files.get("src/main/java/app/library/support/" + name + ".java"));
        }
        app = InMemoryJava.compile(sources);
        searchCatalog = app.call(SUPPORT + "Probe", "SEARCH_CATALOG");
        search = app.call(SUPPORT + "Probe", "search");
    }

    private static final String[] WORDS = {"haus", "garten", "wald", "fluss", "stadt", "nacht", "licht", "stern", "meer",
        "berg", "kind", "zeit", "reise", "feuer", "wasser", "sommer", "winter", "traum", "spiel", "brief", "insel"};
    private static final String[] GENRES = {"krimi", "roman", "sachbuch", "lyrik", "thriller"};
    private static final String[] BRANCHES = {"mitte", "nord", "sued", "west"};

    /** {@code count} copies with words from a small vocabulary; the copies named in {@code special} get "Zebrafink". */
    private static List<Map<String, Object>> catalog(int count, int... special) {
        Random random = new Random(11);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            String title = WORDS[random.nextInt(WORDS.length)] + " " + WORDS[random.nextInt(WORDS.length)]
                    + (random.nextInt(4) == 0 ? "e" : "") + " Straße " + WORDS[random.nextInt(WORDS.length)];
            for (int s : special) {
                if (s == i) {
                    title = "Der Zebrafink";
                }
            }
            row.put("id", String.format("c%05d", i));
            row.put("titleId", "t" + i);
            row.put("title", title);
            row.put("authors", random.nextBoolean() ? "Anna Müller" : "Max Lenz");
            row.put("subjects", List.of(WORDS[random.nextInt(WORDS.length)], WORDS[random.nextInt(WORDS.length)]));
            row.put("genre", GENRES[random.nextInt(GENRES.length)]);
            row.put("branch", BRANCHES[random.nextInt(BRANCHES.length)]);
            row.put("lat", 51 + random.nextDouble());
            row.put("lng", 7 + random.nextDouble());
            row.put("shelfMark", "S " + i);
            row.put("status", random.nextInt(3) == 0 ? "on-loan" : "available");
            rows.add(row);
        }
        return rows;
    }

    /** A store that answers every row whatever it is asked, as the scan before the fix did. */
    private Object scanEverything(List<Map<String, Object>> rows) {
        Object memory = app.call(SUPPORT + "QueryEngine", "memory", search, rows);
        return store(memory, (method, args) -> method.equals("find") ? rows : null, new AtomicInteger());
    }

    /** Wraps a store, counts the rows its {@code find} answers, and lets {@code override} replace a call. */
    private Object store(Object inner, java.util.function.BiFunction<String, Object[], Object> override, AtomicInteger fetched) {
        Class<?> type = app.type(SUPPORT + "QueryEngine$Store");
        InvocationHandler handler = (proxy, method, args) -> {
            Object answer = override.apply(method.getName(), args);
            if (answer == null) {
                answer = method.invoke(inner, args);
            }
            if (method.getName().equals("find") || method.getName().equals("candidates")) {
                fetched.addAndGet(((List<?>) answer).size());
            }
            return answer;
        };
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler);
    }

    private Object wordless(Object store, Object[] args) {
        try {
            List<Object> out = new ArrayList<>();
            var candidate = app.type(SUPPORT + "QueryEngine$Candidate").getConstructors()[0];
            for (Object row : (List<?>) app.type(SUPPORT + "QueryEngine$Store").getMethod("find", List.class).invoke(store, args[0])) {
                out.add(candidate.newInstance(row, null));
            }
            return out;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private Map<String, Object> run(Map<String, List<String>> request, Object store) {
        Object result = app.call(SUPPORT + "QueryEngine", "run", searchCatalog, request, store);
        try {
            int status = (int) result.getClass().getMethod("status").invoke(result);
            @SuppressWarnings("unchecked")
            Map<String, Object> body = (Map<String, Object>) result.getClass().getMethod("body").invoke(result);
            body.put("status", status);
            return body;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** Catches a search that loads the read model: of 5000 copies with 2 hits, at most a handful leave the store. */
    @Test
    void aSearchFetchesOnlyItsCandidates() {
        List<Map<String, Object>> rows = catalog(5000, 17, 4242);
        AtomicInteger fetched = new AtomicInteger();
        Object store = store(app.call(SUPPORT + "QueryEngine", "memory", search, rows), (m, a) -> null, fetched);

        Map<String, Object> body = run(Map.of("q", List.of("zebrafink")), store);

        assertThat(body.get("total")).isEqualTo(2L);
        assertThat(fetched.get()).as("rows fetched from the store").isLessThanOrEqualTo(10);
    }

    /** Catches narrowing that drops a hit or changes an answer: every query answers what a scan of all rows answers. */
    @Test
    void narrowedAnswersEqualTheFullScan() {
        List<Map<String, Object>> rows = catalog(1500, 3, 900);
        Object narrowed = app.call(SUPPORT + "QueryEngine", "memory", search, rows);
        Object scan = scanEverything(rows);
        List<Map<String, List<String>>> requests = List.of(
                Map.of(),
                Map.of("q", List.of("garten")),
                Map.of("q", List.of("garte")),
                Map.of("q", List.of("gartne")),
                Map.of("q", List.of("strasse")),
                Map.of("q", List.of("muller")),
                Map.of("q", List.of("Mueller nacht")),
                Map.of("q", List.of("krimi")),
                Map.of("q", List.of("zebrafinke")),
                Map.of("q", List.of("!!")),
                Map.of("q", List.of("nichtda")),
                Map.of("q", List.of("stern"), "genres", List.of("roman", "lyrik")),
                Map.of("q", List.of("wald"), "branches", List.of("nord"), "status", List.of("available")),
                Map.of("status", List.of("on-loan"), "page", List.of("3")),
                Map.of("q", List.of("haus"), "near", List.of("51.5,-12.5"), "sort", List.of("distance,title")),
                Map.of("q", List.of("winter"), "sort", List.of("title,branch"), "pageSize", List.of("50")),
                Map.of("genres", List.of("thriller"), "branches", List.of("west", "mitte")));
        for (Map<String, List<String>> request : requests) {
            assertThat(run(request, narrowed)).as(request.toString()).isEqualTo(run(request, scan));
        }
    }

    /** Catches facets that score the corpus again per facet: each row is scored once, whatever the facet count. */
    @Test
    void facetsDoNotRescore() {
        AtomicInteger reads = new AtomicInteger();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> row : catalog(400)) {
            // authors is read by the scorer only: not a sort key, a facet or a filter of search-catalog.
            rows.add(new LinkedHashMap<>(row) {
                @Override
                public Object get(Object key) {
                    if ("authors".equals(key)) {
                        reads.incrementAndGet();
                    }
                    return super.get(key);
                }
            });
        }
        Object store = app.call(SUPPORT + "QueryEngine", "memory", search, rows);
        reads.set(0);
        AtomicInteger fetched = new AtomicInteger();
        // A store without stored words, so the scorer reads each row's text and every read shows.
        Map<String, Object> body = run(Map.of("q", List.of("anna")), store(store, (m, a) -> m.equals("candidates") ? wordless(store, a) : null, fetched));

        assertThat(new ArrayList<Object>(((Map<?, ?>) body.get("facets")).keySet())).containsExactly("genre", "branch");
        // Once when it is scored; the rows of the page once more when they are read whole and checked again.
        int shown = ((List<?>) body.get("items")).size();
        assertThat(shown).isPositive();
        assertThat(reads.get()).as("scorer reads of authors").isEqualTo(fetched.get() + shown);
    }

    /** Catches a read model whose queries scan: the boot indexes exist, the search filter uses them, and only hits leave MongoDB. */
    @Test
    void theBootIndexesExistAndCarryTheSearch() throws Exception {
        Assumptions.assumeTrue(exec("docker", "version", "--format", "{{.Server.Version}}").exitValue() == 0,
                "needs Docker for a throwaway MongoDB");
        String container = "esdm-opencqrs-searchtest-" + ProcessHandle.current().pid();
        assertThat(exec("docker", "run", "-d", "--rm", "--name", container, "-p", "127.0.0.1::27017", "mongo:7").exitValue())
                .as("docker run mongo:7").isZero();
        try {
            String mapped = output("docker", "port", container, "27017/tcp").trim();
            int port = Integer.parseInt(mapped.substring(mapped.lastIndexOf(':') + 1).split("\\s")[0]);
            try (MongoClient client = MongoClients.create("mongodb://127.0.0.1:" + port)) {
                awaitPing(client);
                MongoCollection<Document> collection = client.getDatabase("test").getCollection("rm_catalog");
                String controller = files.get("src/main/java/app/library/read/circulation/catalog/CatalogQueryController.java");
                List<String> indexed = listOf(controller, "INDEXED");
                assertThat(indexed).contains("_words.title", "_second.title", "_words.authors", "status")
                        .doesNotContain("genre", "branch");
                assertThat(controller).contains("MongoStore.ensureIndexes(collection, INDEXED);");

                app.call(SUPPORT + "MongoStore", "ensureIndexes", collection, indexed);
                List<String> keys = new ArrayList<>();
                collection.listIndexes().forEach(index -> keys.addAll(((Document) index.get("key")).keySet()));
                assertThat(keys).containsAll(indexed);

                List<Map<String, Object>> rows = catalog(5000, 17, 4242);
                List<Document> documents = new ArrayList<>();
                for (Map<String, Object> row : rows) {
                    Document document = new Document(row);
                    document.put("_id", document.remove("id"));
                    @SuppressWarnings("unchecked")
                    Map<String, Object> words = (Map<String, Object>) app.call(SUPPORT + "QueryEngine", "words", search, row);
                    document.putAll(words);
                    documents.add(document);
                }
                collection.insertMany(documents);

                Function<Document, Map<String, Object>> decode = document -> {
                    Map<String, Object> row = new LinkedHashMap<>(document);
                    row.put("id", row.remove("_id"));
                    return row;
                };
                Object mongoStore = app.type(SUPPORT + "MongoStore")
                        .getConstructor(MongoCollection.class, Map.class, Function.class)
                        .newInstance(collection, Map.of("id", "_id"), decode);
                AtomicInteger fetched = new AtomicInteger();
                Map<String, Object> body = run(Map.of("q", List.of("zebrafink")), store(mongoStore, (m, a) -> null, fetched));
                assertThat(body.get("total")).isEqualTo(2L);
                assertThat(fetched.get()).as("rows fetched from MongoDB").isLessThanOrEqualTo(10);

                Map<String, Object> byStatus = run(Map.of("q", List.of("garten"), "status", List.of("on-loan")), mongoStore);
                Map<String, Object> scanned = run(Map.of("q", List.of("garten"), "status", List.of("on-loan")), scanEverything(rows));
                assertThat(byStatus).isEqualTo(scanned);

                Document plan = client.getDatabase("test").runCommand(new Document("explain",
                        new Document("find", "rm_catalog").append("filter", new Document("_words.title", "zebrafink"))));
                assertThat(plan.toJson()).contains("IXSCAN").doesNotContain("COLLSCAN");
            }
        } finally {
            exec("docker", "rm", "-f", "-v", container);
        }
    }

    /** The process manager polls only unhalted instances with a due timer, owed commands or a parked inbox, on indexed fields. */
    @Test
    void theProcessManagerPollsOnIndexedFields() {
        String manager = files.get("src/main/java/app/library/processes/LoanWatchProcessManager.java");
        assertThat(manager).contains("createIndex(new Document(\"nextDue\", 1))")
                .contains("createIndex(new Document(\"parked\", 1), new com.mongodb.client.model.IndexOptions().sparse(true))")
                .contains("Criteria.where(\"halted\").in(null, false),")
                .contains("Criteria.where(\"nextDue\").ne(null).lte(at),")
                .contains("Criteria.where(\"outbox.0\").exists(true),")
                .contains("Criteria.where(\"parked\").is(true)))),")
                .contains("Criteria.where(\"halted\").in(null, false).and(\"nextDue\").ne(null).gt(at))")
                .doesNotContain("Query.query(Criteria.where(\"retired\").is(false)),");
    }

    private static List<String> listOf(String source, String name) {
        Matcher list = Pattern.compile("static final List<String> " + name + " = List\\.of\\((.*?)\\);").matcher(source);
        assertThat(list.find()).as(name).isTrue();
        List<String> out = new ArrayList<>();
        Matcher item = Pattern.compile("\"([^\"]*)\"").matcher(list.group(1));
        while (item.find()) {
            out.add(item.group(1));
        }
        return out;
    }

    private static void awaitPing(MongoClient client) throws InterruptedException {
        for (int i = 0; i < 60; i++) {
            try {
                client.getDatabase("admin").runCommand(new Document("ping", 1));
                return;
            } catch (RuntimeException e) {
                Thread.sleep(500);
            }
        }
        throw new AssertionError("mongo did not answer");
    }

    private static Process exec(String... command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
        process.waitFor();
        return process;
    }

    private static String output(String... command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).start();
        String out = new String(process.getInputStream().readAllBytes());
        process.waitFor();
        return out;
    }
}
