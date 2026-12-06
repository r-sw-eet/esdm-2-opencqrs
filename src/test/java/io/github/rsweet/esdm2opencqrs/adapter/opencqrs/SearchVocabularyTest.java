package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 0009 vocabulary of the search app's {@code companies} index on a real MongoDB, driven through the emitted
 * projector and query controller: the words live in {@code rm_companies_vocabulary} and follow the rows.
 */
class SearchVocabularyTest {

    private static final String NAME = "w3-opencqrs-t-mongo";
    private static final int PORT = Containers.freePort();
    private static final String DB = "vocab";
    private static final String PKG = "t.read.listing.companies";

    private static final String DRIVE = """
            package t.read.listing.companies;
            import t.support.*;
            import t.write.listing.company.events.*;
            import org.springframework.data.mongodb.core.MongoTemplate;
            import org.springframework.data.mapping.callback.EntityCallbacks;
            import org.springframework.util.LinkedMultiValueMap;
            public final class Drive {
                // A template that runs the emitted save callbacks, as the app's context wires them.
                public static MongoTemplate mongo(com.mongodb.client.MongoClient client, String database) {
                    MongoTemplate mongo = new MongoTemplate(client, database);
                    mongo.setEntityCallbacks(EntityCallbacks.create(new RowPositions(), new CompaniesSearchWords(), new CompaniesSortCopies()));
                    return mongo;
                }
                public static CompaniesProjector projector(MongoTemplate mongo) {
                    return new CompaniesProjector(mongo);
                }
                public static CompaniesQueryController controller(MongoTemplate mongo) {
                    CompaniesQueryController controller = new CompaniesQueryController(mongo);
                    controller.afterPropertiesSet();
                    return controller;
                }
                public static void listed(CompaniesProjector projector, long position, String id, String name) {
                    Rows.at(position, () -> projector.projectCompanies(new ListedEvent(id, id, name, "Habel", null,
                            java.util.List.of(), java.util.List.of(), "", null, null, null)));
                }
                public static void renamed(CompaniesProjector projector, long position, String id, String name) {
                    Rows.at(position, () -> projector.projectCompanies(new RenamedEvent(id, name)));
                }
                public static Vocabulary vocabulary(com.mongodb.client.MongoCollection<org.bson.Document> rows,
                        com.mongodb.client.MongoCollection<org.bson.Document> words) {
                    return new Vocabulary(rows, words, QueryEngine.wordPaths(CompaniesSearchWords.SEARCH));
                }
                public static Rows<CompaniesRow> rows(MongoTemplate mongo, Vocabulary vocabulary) {
                    return new Rows<>(mongo, CompaniesRow.class, vocabulary::write);
                }
                public static void upsert(Rows<CompaniesRow> rows, long position, String id, String name) {
                    Rows.at(position, () -> rows.upsert(new CompaniesRow(id, id, name, "Habel", null,
                            java.util.List.of(), java.util.List.of(), "", null, null, null)));
                }
                public static void delete(Rows<CompaniesRow> rows, long position, String id) {
                    Rows.at(position, () -> rows.delete(id));
                }
                @SuppressWarnings("unchecked")
                public static java.util.List<String> search(CompaniesQueryController controller, String q) {
                    LinkedMultiValueMap<String, String> request = new LinkedMultiValueMap<>();
                    request.add("q", q);
                    java.util.Map<String, Object> body = (java.util.Map<String, Object>) controller.findCompanies(request).getBody();
                    java.util.List<String> ids = new java.util.ArrayList<>();
                    for (Object item : (java.util.List<Object>) body.get("items")) {
                        ids.add(String.valueOf(((java.util.Map<String, Object>) item).get("id")));
                    }
                    return ids;
                }
            }
            """;

    private static final List<CommandStartedEvent> commands = new CopyOnWriteArrayList<>();
    private static MongoClient client;
    private static InMemoryJava app;

    @BeforeAll
    static void start() {
        String url = Containers.mongo(NAME, PORT);
        CommandListener listener = new CommandListener() {
            @Override
            public void commandStarted(CommandStartedEvent event) {
                commands.add(event);
            }
        };
        client = MongoClients.create(MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(url)).addCommandListener(listener).build());
        client.getDatabase(DB).drop();
        app = RuntimeHarness.compile(false, searchSources());
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        Containers.remove(NAME);
    }

    /** The search app's read side and events, with the read runtime it uses, under base package {@code t}. */
    static Map<String, String> searchSources() {
        var model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", "search", "model")));
        Map<String, String> files = new OpenCqrsAdapter().generate(model, new LinkedHashMap<>(Map.of("basePackage", "t"))).files();
        Map<String, String> sources = new LinkedHashMap<>();
        files.forEach((path, source) -> {
            boolean read = path.startsWith("src/main/java/t/read/listing/companies/") && !path.endsWith("Repository.java");
            boolean events = path.startsWith("src/main/java/t/write/listing/company/events/");
            boolean support = path.startsWith("src/main/java/t/support/") && List.of("Rows", "RowPositions", "QueryEngine",
                    "Text", "Dyn", "MongoStore", "Vocabulary").contains(path.substring("src/main/java/t/support/".length(), path.length() - 5));
            if (read || events || support) {
                sources.put(path.substring("src/main/java/".length(), path.length() - 5).replace('/', '.'), source);
            }
        });
        sources.put(PKG + ".Drive", DRIVE);
        return sources;
    }

    private static Object call(String method, Object... arguments) {
        return app.call(PKG + ".Drive", method, arguments);
    }

    private static MongoCollection<Document> rows() {
        return client.getDatabase(DB).getCollection("rm_companies");
    }

    private static Set<String> vocabulary() {
        return vocabularyOf(DB);
    }

    /** Every first and second spelling of the search fields that some row holds now. */
    @SuppressWarnings("unchecked")
    private static Set<String> heldByRows() {
        Set<String> words = new TreeSet<>();
        for (Document row : rows().find()) {
            for (String root : List.of("_words", "_second")) {
                Document group = row.get(root, Document.class);
                for (String field : List.of("name", "branchTitles", "city", "description")) {
                    if (group != null && group.get(field) instanceof List<?> list) {
                        list.forEach(word -> words.add(String.valueOf(word)));
                    }
                }
            }
        }
        return words;
    }

    private static long count(String command, String collection) {
        return commands.stream()
                .filter(c -> c.getCommandName().equals(command) && collection.equals(c.getCommand().get(command) instanceof org.bson.BsonString s
                        ? s.getValue() : null))
                .count();
    }

    @SuppressWarnings("unchecked")
    private static List<String> search(Object controller, String q) {
        return (List<String>) call("search", controller, q);
    }

    /** A collection that fails the first call of {@code method} after it was armed, once. */
    @SuppressWarnings("unchecked")
    private static MongoCollection<Document> failingOnce(MongoCollection<Document> real, String method, AtomicBoolean armed) {
        return (MongoCollection<Document>) Proxy.newProxyInstance(MongoCollection.class.getClassLoader(),
                new Class<?>[] {MongoCollection.class}, (proxy, called, arguments) -> {
                    if (called.getName().equals(method) && armed.compareAndSet(true, false)) {
                        throw new com.mongodb.MongoSocketReadTimeoutException("store went silent",
                                new com.mongodb.ServerAddress(), new java.net.SocketTimeoutException());
                    }
                    try {
                        return called.invoke(real, arguments);
                    } catch (InvocationTargetException failed) {
                        throw failed.getCause();
                    }
                });
    }

    private static Set<String> vocabularyOf(String database) {
        Set<String> words = new TreeSet<>();
        for (Document word : client.getDatabase(database).getCollection("rm_companies_vocabulary")
                .find(new Document("_id", new Document("$type", "string")))) {
            words.add(word.getString("_id"));
        }
        return words;
    }

    /**
     * Catches a retry that settles only the difference it sees: the failed attempt's row write landed, so on
     * the retry the row already holds the new words and the words it gave up are gone from it.
     */
    @Test
    void aFailedAttemptSettlesAllTheRowsWordsOnItsRetry() {
        String database = "vocabretry";
        client.getDatabase(database).drop();
        Object mongo = call("mongo", client, database);
        MongoCollection<Document> rowsCollection = client.getDatabase(database).getCollection("rm_companies");
        AtomicBoolean dropFails = new AtomicBoolean();
        AtomicBoolean addFails = new AtomicBoolean();
        MongoCollection<Document> words = failingOnce(failingOnce(
                client.getDatabase(database).getCollection("rm_companies_vocabulary"), "deleteOne", dropFails), "bulkWrite", addFails);
        Object rows = call("rows", mongo, call("vocabulary", rowsCollection, words));

        call("upsert", rows, 1L, "a", "Alpha Beta");
        assertThat(vocabularyOf(database)).contains("alpha", "beta");

        dropFails.set(true);
        assertThatThrownBy(() -> call("upsert", rows, 2L, "a", "Gamma")).as("the drop fails after the row was written");
        call("upsert", rows, 2L, "a", "Gamma");
        assertThat(vocabularyOf(database)).as("the retry drops what the first attempt gave up").doesNotContain("alpha", "beta")
                .contains("gamma");

        addFails.set(true);
        assertThatThrownBy(() -> call("upsert", rows, 3L, "a", "Delta")).as("the add fails after the row was written");
        call("upsert", rows, 3L, "a", "Delta");
        assertThat(vocabularyOf(database)).as("the retry adds what the first attempt gained").contains("delta")
                .doesNotContain("gamma");

        call("delete", rows, 4L, "a");
        assertThat(vocabularyOf(database)).as("a deleted row's words leave with it").isEmpty();
    }

    /** Blueprint write_words: the words come from the row read back, so a write the row refused (an older event) adds none. */
    @Test
    void aRefusedRowWriteAddsNoneOfItsWordsToTheVocabulary() {
        String database = "vocabrefused";
        client.getDatabase(database).drop();
        Object mongo = call("mongo", client, database);
        Object rows = call("rows", mongo, call("vocabulary", client.getDatabase(database).getCollection("rm_companies"),
                client.getDatabase(database).getCollection("rm_companies_vocabulary")));

        call("upsert", rows, 5L, "a", "Alpha");
        call("upsert", rows, 3L, "a", "Zulu");
        call("delete", rows, 4L, "a");

        assertThat(vocabularyOf(database)).as("neither the refused upsert nor the refused delete changed a word")
                .contains("alpha").doesNotContain("zulu");
    }

    /**
     * Catches a search that reads the distinct words of every row on every request, and a vocabulary that
     * keeps a word no row holds any more, misses one a row gained, takes a refused replay's words or stays
     * stale after a restart.
     */
    @Test
    void theVocabularyIsTheWordsTheRowsHoldNow() {
        Object mongo = call("mongo", client, DB);
        Object projector = call("projector", mongo);
        Object controller = call("controller", mongo);

        call("listed", projector, 1L, "a", "Haus am See");
        call("listed", projector, 2L, "b", "Garten Haus");
        assertThat(vocabulary()).as("the words of both rows").isNotEmpty().isEqualTo(heldByRows());
        assertThat(search(controller, "see")).containsExactly("a");

        call("renamed", projector, 3L, "a", "Villa");
        assertThat(vocabulary()).as("after a rename").isEqualTo(heldByRows()).doesNotContain("see").contains("haus", "villa");
        assertThat(search(controller, "see")).as("the word left with its last row").isEmpty();
        assertThat(search(controller, "villa")).containsExactly("a");

        call("listed", projector, 1L, "a", "Uralt Text");
        assertThat(vocabulary()).as("a replayed older event the row refused adds nothing").doesNotContain("uralt").isEqualTo(heldByRows());

        commands.clear();
        assertThat(search(controller, "haus")).containsExactly("b");
        assertThat(search(controller, "garten")).containsExactly("b");
        assertThat(count("distinct", "rm_companies")).as("distinct word reads of two searches").isZero();
        assertThat(count("find", "rm_companies_vocabulary")).as("the word set is read once, then the version only").isLessThanOrEqualTo(3);

        MongoCollection<Document> words = client.getDatabase(DB).getCollection("rm_companies_vocabulary");
        words.insertOne(new Document("_id", "verwaist"));
        words.deleteOne(new Document("_id", "villa"));
        call("controller", mongo);
        assertThat(vocabulary()).as("the start makes the vocabulary equal to the rows").isEqualTo(heldByRows());
        assertThat(search(controller, "villa")).as("the copy of an earlier version is dropped").containsExactly("a");
    }
}
