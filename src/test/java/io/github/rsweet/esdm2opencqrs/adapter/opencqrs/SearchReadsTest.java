package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The search app's two indexes on a real MongoDB: slim candidates with cut word arrays and the page
 * read whole answer exactly what whole rows scored from their text answer, and read far less.
 */
class SearchReadsTest {

    private static final String SUPPORT = "app.search.support.";
    private static final String[] STEMS = {"Maschinenbau", "Maschinenhandel", "Maschinen", "Müller", "Mueller", "Muller",
        "Straßenbau", "Strassenbau", "Handel", "Hantel", "Handle", "Weber 2", "Weber 10", "Fräserei", "Dreherei", "Zerspanung",
        "Öko", "Oeko", "Bäckerei", "1. FC", "Élan", "elan", "Gießerei", "Giesserei"};
    private static final String[] FORMS = {"GmbH", "GmbH & Co. KG", "AG", "e.K.", ""};
    private static final String[] CITIES = {"Halwe (Wesma.)", "Gütermark", "Bielwalde", "Münster", "Steinbrink", ""};
    private static final String[] DISTRICTS = {"GT", "BI", "MS", "HF"};
    private static final String[][] BRANCHES = {{"28.41", "Herstellung von Werkzeugmaschinen für die Metallbearbeitung"},
        {"46.69", "Großhandel mit sonstigen Maschinen und Ausrüstungen"}, {"25.62", "Mechanik, Fräsen und Drehen"},
        {"10.71", "Herstellung von Backwaren"}, {"24.51", "Eisengießereien"}};
    private static final String[] PHRASES = {"Technischer Handel für Industriebedarf", "Präzisionsteile, gefräst und gedreht",
        "Bearbeitung von Stahl", "Wir verarbeiten Holz", "Brot und Brötchen seit 1900", "Maschinen für die Straße"};

    private static InMemoryJava app;
    private static final Map<String, Object> specs = new LinkedHashMap<>();
    private static final Map<String, Object> searches = new LinkedHashMap<>();
    private static String container;
    private static MongoClient client;
    private static final Map<String, MongoCollection<Document>> collections = new LinkedHashMap<>();
    private static List<Map<String, Object>> rows;

    @BeforeAll
    static void loadSearch() throws Exception {
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/search/model")));
        Map<String, String> files = new OpenCqrsAdapter().generate(model, new LinkedHashMap<>(Map.of("basePackage", "app.search"))).files();
        StringBuilder probe = new StringBuilder("package app.search.support;\npublic final class Probe {\n");
        Pattern spec = Pattern.compile("private static final QueryEngine\\.Spec (\\w+) = (new QueryEngine\\.Spec\\(.*?\\));\\n", Pattern.DOTALL);
        for (String readModel : List.of("companies", "companiestuned")) {
            String type = readModel.equals("companies") ? "Companies" : "CompaniesTuned";
            String controller = files.get("src/main/java/app/search/read/listing/" + readModel + "/" + type + "QueryController.java");
            Matcher found = spec.matcher(controller);
            while (found.find()) {
                specs.put(found.group(1), null);
                probe.append("    public static QueryEngine.Spec ").append(found.group(1)).append("() { return ")
                        .append(found.group(2).replace("app.search.support.", "")).append("; }\n");
            }
        }
        probe.append("}\n");
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put(SUPPORT + "Probe", probe.toString());
        for (String name : List.of("QueryEngine", "Text", "Dyn", "MongoStore")) {
            sources.put(SUPPORT + name, files.get("src/main/java/app/search/support/" + name + ".java"));
        }
        app = InMemoryJava.compile(sources);
        for (String name : new ArrayList<>(specs.keySet())) {
            Object value = app.call(SUPPORT + "Probe", name);
            specs.put(name, value);
            searches.put(name, value.getClass().getMethod("search").invoke(value));
        }
        assertThat(specs).containsKeys("FIND_COMPANIES", "FIND_COMPANIES_TUNED");

        Assumptions.assumeTrue(exec("docker", "version", "--format", "{{.Server.Version}}").exitValue() == 0,
                "needs Docker for a throwaway MongoDB");
        container = "esdm-opencqrs-searchreads-" + ProcessHandle.current().pid();
        assertThat(exec("docker", "run", "-d", "--rm", "--name", container, "-p", "127.0.0.1::27017", "mongo:7").exitValue())
                .as("docker run mongo:7").isZero();
        String mapped = new String(exec("docker", "port", container, "27017/tcp").getInputStream().readAllBytes()).trim();
        int port = Integer.parseInt(mapped.substring(mapped.lastIndexOf(':') + 1).split("\\s")[0]);
        client = MongoClients.create("mongodb://127.0.0.1:" + port);
        awaitPing();

        rows = companies(1500);
        for (String name : specs.keySet()) {
            MongoCollection<Document> collection = client.getDatabase("test").getCollection(name.toLowerCase());
            List<Document> documents = new ArrayList<>();
            for (Map<String, Object> row : rows) {
                Document document = new Document(row);
                document.put("_id", document.remove("id"));
                document.putAll(castMap(app.call(SUPPORT + "QueryEngine", "words", searches.get(name), row)));
                documents.add(document);
            }
            collection.insertMany(documents);
            collections.put(name, collection);
        }
    }

    @AfterAll
    static void stopMongo() throws Exception {
        if (client != null) {
            client.close();
        }
        if (container != null) {
            exec("docker", "rm", "-f", "-v", container);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static List<Map<String, Object>> companies(int count) {
        Random random = new Random(11);
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            String[] branch = BRANCHES[random.nextInt(BRANCHES.length)];
            String[] second = BRANCHES[random.nextInt(BRANCHES.length)];
            row.put("id", String.format("co-%04d", random.nextInt(10_000)) + "-" + i);
            row.put("slug", "slug-" + i);
            // Few distinct names, so relevance and name ties are common and the key decides.
            row.put("name", STEMS[random.nextInt(STEMS.length)] + " " + FORMS[random.nextInt(FORMS.length)]);
            row.put("city", random.nextInt(20) == 0 ? null : CITIES[random.nextInt(CITIES.length)]);
            row.put("district", DISTRICTS[random.nextInt(DISTRICTS.length)]);
            row.put("branchCodes", random.nextInt(15) == 0 ? List.of() : List.of(branch[0], second[0]));
            row.put("branchTitles", random.nextInt(15) == 0 ? List.of() : List.of(branch[1], second[1]));
            row.put("description", random.nextInt(10) == 0 ? null : PHRASES[random.nextInt(PHRASES.length)]
                    + (random.nextBoolean() ? "" : ", " + PHRASES[random.nextInt(PHRASES.length)]));
            boolean placed = random.nextInt(12) != 0;
            row.put("lat", placed ? 51.9 + random.nextInt(40) / 100.0 : null);
            row.put("lng", placed ? 8.3 + random.nextInt(40) / 100.0 : null);
            row.put("listedOn", String.format("20%02d-%02d-%02d", 19 + random.nextInt(7), 1 + random.nextInt(12), 1 + random.nextInt(28)));
            out.add(row);
        }
        return out;
    }

    /** Decodes a stored document the way the app does, and counts how many came with a description. */
    private static Function<Document, Map<String, Object>> decode(AtomicInteger described) {
        return document -> {
            if (document.containsKey("description")) {
                described.incrementAndGet();
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", document.get("_id"));
            for (String column : List.of("slug", "name", "city", "district", "branchCodes", "branchTitles", "description", "lat", "lng", "listedOn")) {
                row.put(column, document.get(column));
            }
            return row;
        };
    }

    private static Object mongoStore(String spec, AtomicInteger described) throws Exception {
        return app.type(SUPPORT + "MongoStore").getConstructor(MongoCollection.class, Map.class, Function.class)
                .newInstance(collections.get(spec), Map.of("id", "_id"), decode(described));
    }

    /** The read path before slim candidates: every candidate a whole row, scored from its own text. */
    private static Object wholeRows(Object store) {
        Class<?> type = app.type(SUPPORT + "QueryEngine$Store");
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getName().equals("candidates")) {
                List<Object> out = new ArrayList<>();
                var candidate = app.type(SUPPORT + "QueryEngine$Candidate").getConstructors()[0];
                for (Object row : (List<?>) type.getMethod("find", List.class).invoke(store, args[0])) {
                    out.add(candidate.newInstance(row, null));
                }
                return out;
            }
            if (method.getName().equals("whole")) {
                List<Object> out = new ArrayList<>();
                for (Object candidate : (List<?>) args[0]) {
                    out.add(candidate.getClass().getMethod("row").invoke(candidate));
                }
                return out;
            }
            return method.invoke(store, args);
        };
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler);
    }

    private static String run(String spec, Map<String, List<String>> request, Object store) {
        Object result = app.call(SUPPORT + "QueryEngine", "run", specs.get(spec), request, store);
        try {
            return result.getClass().getMethod("status").invoke(result) + " " + result.getClass().getMethod("body").invoke(result);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static List<Map<String, List<String>>> requests(String spec) {
        List<Map<String, List<String>>> out = new ArrayList<>();
        List<String> words = spec.equals("FIND_COMPANIES_TUNED")
                ? List.of("fraesen", "fräsen", "zerspanung", "drehen", "gefraesen", "bearbeitung", "verarbeiten", "maschine",
                    "maschinen werkzeug", "giesserei", "brot", "xylophon", "", "  ")
                : List.of("maschinenbau", "masch", "maschinenbua", "mascihnen", "mueller", "müller", "muller", "strasse", "straße",
                    "handel", "hantel", "weber", "10", "gmbh & co", "oeko", "öko", "elan", "fc", "giesserei", "brot brötchen",
                    "xylophonbau", "zz", "", "   ", "a b c");
        for (String word : words) {
            out.add(Map.of("q", List.of(word)));
            if (spec.equals("FIND_COMPANIES")) {
                out.add(Map.of("q", List.of(word), "districts", List.of("GT")));
                out.add(Map.of("q", List.of(word), "branch", List.of("46.69"), "pageSize", List.of("50")));
                out.add(Map.of("q", List.of(word), "sort", List.of("distance"), "near", List.of("52.02,-11.47")));
                out.add(Map.of("q", List.of(word), "sort", List.of("name"), "page", List.of("2")));
            } else {
                out.add(Map.of("q", List.of(word), "page", List.of("2"), "pageSize", List.of("5")));
            }
        }
        if (spec.equals("FIND_COMPANIES")) {
            out.add(Map.of());
            out.add(Map.of("sort", List.of("distance"), "near", List.of("52.02,-11.47")));
            out.add(Map.of("sort", List.of("distance"), "near", List.of("52.1,-11.6"), "page", List.of("40")));
            out.add(Map.of("sort", List.of("name"), "page", List.of("3"), "districts", List.of("GT")));
            out.add(Map.of("sort", List.of("-listedOn"), "districts", List.of("BI", "MS"), "pageSize", List.of("50")));
            out.add(Map.of("branch", List.of("25.62"), "sort", List.of("name")));
            out.add(Map.of("page", List.of("9999999999")));
            out.add(Map.of("sort", List.of("distance")));
            out.add(Map.of("near", List.of("52.02,-11.47")));
        }
        return out;
    }

    /** Catches a slim path that changes an answer: rows, order, scores, facets, counts and matchedIn. */
    @Test
    void slimCandidatesAnswerWhatWholeRowsAnswer() throws Exception {
        for (String spec : specs.keySet()) {
            Object slim = mongoStore(spec, new AtomicInteger());
            Object whole = wholeRows(mongoStore(spec, new AtomicInteger()));
            Object memory = app.call(SUPPORT + "QueryEngine", "memory", searches.get(spec), rows);
            int answered = 0;
            for (Map<String, List<String>> request : requests(spec)) {
                String expected = run(spec, request, whole);
                if (!expected.contains("total=0")) {
                    answered++;
                }
                assertThat(run(spec, request, slim)).as(spec + " " + request).isEqualTo(expected);
                assertThat(run(spec, request, memory)).as(spec + " in memory " + request).isEqualTo(expected);
            }
            assertThat(answered).as(spec + ": requests with hits").isGreaterThan(requests(spec).size() / 2);
        }
    }

    /** Catches a search that reads every candidate whole: only the page's rows come with their description. */
    @Test
    void onlyThePageIsReadWhole() throws Exception {
        for (Map<String, List<String>> request : List.of(Map.of("sort", List.<String>of("distance"), "near", List.of("52.02,-11.47")),
                Map.of("q", List.of("maschinen")), Map.of("sort", List.of("name"), "districts", List.of("GT")))) {
            AtomicInteger described = new AtomicInteger();
            String answer = run("FIND_COMPANIES", request, mongoStore("FIND_COMPANIES", described));
            assertThat(answer).startsWith("200 ");
            assertThat(described.get()).as("rows read with their description for " + request).isLessThanOrEqualTo(15);
            AtomicInteger before = new AtomicInteger();
            assertThat(run("FIND_COMPANIES", request, wholeRows(mongoStore("FIND_COMPANIES", before)))).isEqualTo(answer);
            assertThat(before.get()).as("the whole-row path reads every candidate whole").isGreaterThan(100);
        }
    }

    private static Map<String, Object> company(String id, String name, Object district, Object branchCodes) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("slug", id);
        row.put("name", name);
        row.put("city", "Bielwalde");
        row.put("district", district);
        row.put("branchCodes", branchCodes);
        row.put("branchTitles", List.of());
        row.put("description", null);
        row.put("lat", null);
        row.put("lng", null);
        row.put("listedOn", "2024-01-01");
        return row;
    }

    private static Map<String, Object> body(Map<String, List<String>> request, Object store) throws Exception {
        Object result = app.call(SUPPORT + "QueryEngine", "run", specs.get("FIND_COMPANIES"), request, store);
        assertThat(result.getClass().getMethod("status").invoke(result)).isEqualTo(200);
        return castMap(result.getClass().getMethod("body").invoke(result));
    }

    /** Catches a facet that counts whatever a row holds in its field: a number or a boolean became a value of its own. */
    @Test
    void facetsCountOnlyStrings() throws Exception {
        List<Map<String, Object>> held = new ArrayList<>();
        held.add(company("f-1", "Maschinenbau GmbH", "GT", List.of("28.41", "46.69")));
        held.add(company("f-2", "Maschinenbau AG", "GT", java.util.Arrays.asList("28.41", 7, null)));
        held.add(company("f-3", "Handel GmbH", 5, List.of(true)));
        held.add(company("f-4", "Handel AG", true, null));
        Object store = app.call(SUPPORT + "QueryEngine", "memory", searches.get("FIND_COMPANIES"), held);

        Map<String, Object> facets = castMap(body(Map.of(), store).get("facets"));

        assertThat(facets.get("district").toString()).isEqualTo("[{value=GT, count=2}]");
        assertThat(facets.get("branchCodes").toString()).isEqualTo("[{value=28.41, count=2}, {value=46.69, count=1}]");
    }

    /** Catches a page that shows rows which changed after they were scored: gone, outside the filter, or without the words. */
    @Test
    void aRowThatNoLongerMatchesWhenThePageIsReadLeavesThePage() throws Exception {
        List<Map<String, Object>> scored = new ArrayList<>();
        for (int n = 1; n <= 5; n++) {
            scored.add(company("p-" + n, "Maschinenbau GmbH", "GT", List.of("28.41")));
        }
        // What the store holds by the time the page is read whole.
        Map<String, Map<String, Object>> later = new LinkedHashMap<>();
        later.put("p-2", null);
        later.put("p-3", company("p-3", "Maschinenbau GmbH", "BI", List.of("28.41")));
        later.put("p-4", company("p-4", "Bäckerei GmbH", "GT", List.of("28.41")));
        later.put("p-5", company("p-5", "Maschinenbau AG", "GT", List.of("28.41")));
        Object memory = app.call(SUPPORT + "QueryEngine", "memory", searches.get("FIND_COMPANIES"), scored);
        Class<?> type = app.type(SUPPORT + "QueryEngine$Store");
        InvocationHandler handler = (proxy, method, args) -> {
            if (!method.getName().equals("whole")) {
                return method.invoke(memory, args);
            }
            List<Object> out = new ArrayList<>();
            for (Object candidate : (List<?>) args[0]) {
                Map<String, Object> row = castMap(candidate.getClass().getMethod("row").invoke(candidate));
                Map<String, Object> now = later.containsKey(row.get("id")) ? later.get(row.get("id")) : row;
                if (now != null) {
                    out.add(now);
                }
            }
            return out;
        };
        Object store = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler);

        Map<String, Object> answer = body(Map.of("q", List.of("maschinenbau"), "districts", List.of("GT")), store);

        List<Object> ids = new ArrayList<>();
        for (Object item : (List<?>) answer.get("items")) {
            ids.add(castMap(item).get("id"));
        }
        assertThat(ids).as("the rows that still match, as they are now").containsExactly("p-1", "p-5");
        assertThat(castMap(((List<?>) answer.get("items")).get(1)).get("name")).isEqualTo("Maschinenbau AG");
        assertThat((List<?>) answer.get("hits")).as("one entry per item shown").hasSize(2);
        assertThat(answer.get("total")).as("the total stays as scored").isEqualTo(5L);
        assertThat(castMap(answer.get("facets")).get("district").toString()).as("the facets stay as scored")
                .isEqualTo("[{value=GT, count=5}]");
    }

    /** Catches the independent reads of one search (the word lists of every field) run one after another. */
    @Test
    void theWordListsOfOneSearchAreReadAtOnce() throws Exception {
        List<Map<String, Object>> held = new ArrayList<>();
        held.add(company("w-1", "Maschinenbau GmbH", "GT", List.of("28.41")));
        Object memory = app.call(SUPPORT + "QueryEngine", "memory", searches.get("FIND_COMPANIES"), held);
        Class<?> type = app.type(SUPPORT + "QueryEngine$Store");
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        InvocationHandler handler = (proxy, method, args) -> {
            if (method.getName().equals("distinct")) {
                reads.incrementAndGet();
                Thread.sleep(300);
            }
            try {
                return method.invoke(memory, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        };
        Object store = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler);

        long start = System.nanoTime();
        body(Map.of("q", List.of("maschinenbau")), store);
        long millis = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertThat(reads.get()).as("word lists read").isGreaterThan(1);
        assertThat(millis).as(reads.get() + " word lists of 300 ms each, read at once").isLessThan(300L * reads.get() - 150);
    }

    private static void awaitPing() throws InterruptedException {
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
        if (!process.waitFor(5, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new AssertionError("timed out: " + String.join(" ", command));
        }
        return process;
    }
}
