package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.io.IOException;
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
 * The directory lists on a real MongoDB: a list without words pages in the store and answers exactly
 * what the app's own filter, sort and page over every row answers.
 */
class DirectoryReadsTest {

    private static final String SUPPORT = "app.directory.support.";
    private static final String[] NAMES = {"Müller", "Mueller", "Öko", "Zander", "Äpfel", "apfel", "Bäckerei", "Baeckerei",
        "Schmidt", "schmidt", "Weber 10", "Weber 2", "Ölmühle", "Straße", "Strasse", "Ärzte", "", "Élan", "elan", "1. FC"};
    private static final String[] DISTRICTS = {"Mitte", "Nord", "Süd", "West", "Ost"};
    private static final String[] BRANCHES = {"C10", "C11", "G47", "J62", "M69", "N82"};

    private static InMemoryJava app;
    private static Map<String, Object> specs = new LinkedHashMap<>();
    private static Object sorted;
    private static String container;
    private static MongoClient client;
    private static MongoCollection<Document> collection;
    private static List<Map<String, Object>> rows;

    @BeforeAll
    static void loadDirectory() throws Exception {
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/directory/model")));
        Map<String, String> files = new OpenCqrsAdapter().generate(model, new LinkedHashMap<>(Map.of())).files();
        String controller = files.get("src/main/java/app/directory/read/listing/companies/CompaniesQueryController.java");
        assertThat(controller).contains("MongoStore.backfillSortCopies(collection, SORTED, this::decode);",
                "new MongoStore(mongo.getCollection(mongo.getCollectionName(CompaniesRow.class)), STORED, this::decode, SORTED)");
        assertThat(files.get("src/main/java/app/directory/read/listing/companies/CompaniesSortCopies.java"))
                .contains("document.put(MongoStore.SORT, MongoStore.sortCopies(CompaniesQueryController.SORTED, CompaniesQueryController.row(row)));");

        StringBuilder probe = new StringBuilder("package app.directory.support;\npublic final class Probe {\n");
        Matcher spec = Pattern.compile("private static final QueryEngine\\.Spec (\\w+) = (new QueryEngine\\.Spec\\(.*?\\));\\n",
                Pattern.DOTALL).matcher(controller);
        List<String> names = new ArrayList<>();
        while (spec.find()) {
            names.add(spec.group(1));
            probe.append("    public static QueryEngine.Spec ").append(spec.group(1)).append("() { return ")
                    .append(spec.group(2)).append("; }\n");
        }
        Matcher constant = Pattern.compile("static final Map<String, QueryEngine\\.Kind> SORTED = (.*?);\\n").matcher(controller);
        assertThat(constant.find()).as("the sorted columns").isTrue();
        probe.append("    public static java.util.Map<String, QueryEngine.Kind> sorted() { return ")
                .append(constant.group(1).replace("Map.ofEntries", "java.util.Map.ofEntries")).append("; }\n}\n");

        Map<String, String> sources = new LinkedHashMap<>();
        sources.put(SUPPORT + "Probe", probe.toString());
        for (String name : List.of("QueryEngine", "Text", "Dyn", "MongoStore")) {
            sources.put(SUPPORT + name, files.get("src/main/java/app/directory/support/" + name + ".java"));
        }
        app = InMemoryJava.compile(sources);
        for (String name : names) {
            specs.put(name, app.call(SUPPORT + "Probe", name));
        }
        sorted = app.call(SUPPORT + "Probe", "sorted");
        assertThat(sorted.toString()).contains("name=TEXT", "listedOn=BYTES", "id=BYTES");

        Assumptions.assumeTrue(exec("docker", "version", "--format", "{{.Server.Version}}").exitValue() == 0,
                "needs Docker for a throwaway MongoDB");
        container = "esdm-opencqrs-dirtest-" + ProcessHandle.current().pid();
        assertThat(exec("docker", "run", "-d", "--rm", "--name", container, "-p", "127.0.0.1::27017", "mongo:7").exitValue())
                .as("docker run mongo:7").isZero();
        String mapped = new String(exec("docker", "port", container, "27017/tcp").getInputStream().readAllBytes()).trim();
        int port = Integer.parseInt(mapped.substring(mapped.lastIndexOf(':') + 1).split("\\s")[0]);
        client = MongoClients.create("mongodb://127.0.0.1:" + port);
        awaitPing();
        collection = client.getDatabase("test").getCollection("companies");

        rows = companies(3000);
        List<Document> documents = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Document document = new Document(row);
            document.put("_id", document.remove("id"));
            // Half the rows come without copies, as rows stored before the read model kept them.
            if (documents.size() % 2 == 0) {
                document.put("_sort", app.call(SUPPORT + "MongoStore", "sortCopies", sorted, row));
            }
            documents.add(document);
        }
        collection.insertMany(documents);
        app.call(SUPPORT + "MongoStore", "backfillSortCopies", collection, sorted, decode(new AtomicInteger()));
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

    private static List<Map<String, Object>> companies(int count) {
        Random random = new Random(7);
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", String.format("co-%05d", random.nextInt(1_000_000)) + "-" + i);
            row.put("slug", "slug-" + i);
            row.put("name", NAMES[random.nextInt(NAMES.length)] + (random.nextInt(3) == 0 ? "" : " " + random.nextInt(40)));
            row.put("district", DISTRICTS[random.nextInt(DISTRICTS.length)]);
            row.put("branchCodes", List.of(BRANCHES[random.nextInt(BRANCHES.length)], BRANCHES[random.nextInt(BRANCHES.length)]));
            row.put("listedOn", String.format("2024-%02d-%02d", 1 + random.nextInt(12), 1 + random.nextInt(28)));
            out.add(row);
        }
        return out;
    }

    private static Function<Document, Map<String, Object>> decode(AtomicInteger decoded) {
        return document -> {
            decoded.incrementAndGet();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", document.get("_id"));
            for (String column : List.of("slug", "name", "district", "branchCodes", "listedOn")) {
                row.put(column, document.get(column));
            }
            return row;
        };
    }

    private static Object mongoStore(AtomicInteger decoded) throws Exception {
        return app.type(SUPPORT + "MongoStore").getConstructor(MongoCollection.class, Map.class, Function.class, Map.class)
                .newInstance(collection, Map.of("id", "_id"), decode(decoded), sorted);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> run(String spec, Map<String, List<String>> request, Object store) {
        Object result = app.call(SUPPORT + "QueryEngine", "run", specs.get(spec), request, store);
        try {
            Map<String, Object> body = new LinkedHashMap<>((Map<String, Object>) result.getClass().getMethod("body").invoke(result));
            body.put("status", result.getClass().getMethod("status").invoke(result));
            return body;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** Catches a list that loads the whole read model into the app to sort and page it. */
    @Test
    void aListPagesInTheStore() throws Exception {
        AtomicInteger decoded = new AtomicInteger();
        Map<String, Object> body = run("FIND_COMPANIES", Map.of("page", List.of("7")), mongoStore(decoded));
        assertThat(body.get("total")).isEqualTo(3000L);
        assertThat((List<?>) body.get("items")).hasSize(15);
        assertThat(decoded.get()).as("rows decoded for one page").isEqualTo(15);

        String plan = client.getDatabase("test").runCommand(new Document("explain", new Document("find", "companies")
                .append("sort", new Document("_sort.name", 1).append("_sort.id", 1)).append("limit", 15))).toJson();
        assertThat(plan).as("the name order runs on an index").contains("IXSCAN");
    }

    /** Catches a store order that differs from the app's German sort copy, its ties or its filters. */
    @Test
    void storePagesAnswerWhatTheAppAnswers() throws Exception {
        Object mongo = mongoStore(new AtomicInteger());
        Object memory = app.call(SUPPORT + "QueryEngine", "memory", null, rows);
        List<Map<String, List<String>>> requests = List.of(
                Map.of(),
                Map.of("page", List.of("2")),
                Map.of("page", List.of("200")),
                Map.of("page", List.of("9999999999")),
                Map.of("sort", List.of("-listedOn"), "pageSize", List.of("50"), "page", List.of("3")),
                Map.of("districts", List.of("Süd", "Ost")),
                Map.of("districts", List.of("Nord"), "branch", List.of("J62"), "page", List.of("2")),
                Map.of("branches", List.of("C10", "M69"), "sort", List.of("-listedOn")),
                Map.of("branch", List.of("nope")),
                Map.of("sort", List.of("bogus")),
                Map.of("pageSize", List.of("51")));
        for (Map<String, List<String>> request : requests) {
            assertThat(run("FIND_COMPANIES", request, mongo)).as(request.toString())
                    .isEqualTo(run("FIND_COMPANIES", request, memory));
        }
        for (Map<String, List<String>> request : List.of(Map.<String, List<String>>of(), Map.of("districts", List.of("West")))) {
            assertThat(run("MAP_COMPANIES", request, mongo)).as("map " + request)
                    .isEqualTo(run("MAP_COMPANIES", request, memory));
        }
        assertThat(run("GET_COMPANY_BY_SLUG", Map.of("slug", List.of("slug-42")), mongo))
                .isEqualTo(run("GET_COMPANY_BY_SLUG", Map.of("slug", List.of("slug-42")), memory));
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
