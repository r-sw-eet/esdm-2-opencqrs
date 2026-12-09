package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Rows, queries, the search and its vocabulary on a real read store. */
class ReadSideTest {

    private static void search(String expected, String body) {
        Drivers.fresh("search", expected, body, "Companies");
    }

    private static void directory(String expected, String body) {
        Drivers.fresh("directory", expected, body, "Companies");
    }

    // blueprint-test: R3-7.query-refusals-name-code-query-and-parameter
    @Test
    void queryRefusalsNameCodeQueryAndParameter() {
        directory("[[400, 'INVALID_INPUT', true, {'errorCode': 'INVALID_PARAMETER', 'query': 'find-companies', 'parameter': 'page'}],"
                + " [400, 'INVALID_INPUT', true, {'errorCode': 'UNKNOWN_PARAMETER', 'query': 'find-companies', 'parameter': 'district'}]]", """
                web();
                positions();
                List<Object> out = new ArrayList<>();
                for (String request : List.of("page=two", "district=ML")) {
                    Answered answer = get("/listing/find-companies?" + request);
                    out.add(List.of(answer.status(), answer.body().get("error"), !String.valueOf(answer.body().get("message")).isBlank(), answer.body().get("details")));
                }
                return out;""");
    }

    // ---- the vocabulary -------------------------------------------------------------------------------------

    // blueprint-test: S3-query.vocabulary-equals-the-words-of-the-rows
    @Test
    void vocabularyEqualsTheWordsOfTheRows() {
        search("[true, true, true, ['c2'], [], true, ['c3'], []]", """
                listed(1, "c1", "name", "Hammerwerk Süd");
                listed(2, "c2", "name", "Gießerei Nord");
                listed(3, "c3", "name", "Zahnrad Ost");
                List<Object> out = new ArrayList<>(List.of(held().size() > 5 && vocabulary().equals(held())));
                listed(4, "c1", "name", "Hammerwerk Süd");
                out.add(vocabulary().equals(held()));
                renamed(5, "c2", "Drahtzieherei");
                renamed(6, "c2", "Walzwerk");
                out.add(vocabulary().equals(held()));
                out.add(ids("q=walzwerk"));
                out.add(ids("q=drahtzieherei"));
                var words = store0().getCollection("rm_companies_vocabulary");
                words.insertOne(new Document("_id", "verwaist"));
                words.deleteOne(new Document("_id", "zahnrad"));
                new Upgrade(store0()).run(ReadModels.ALL);
                renamed(7, "c3", "Presswerk");
                new Upgrade(store0()).run(ReadModels.ALL);
                out.add(vocabulary().equals(held()));
                out.add(ids("q=presswerk"));
                out.add(ids("q=zahnrad"));
                return out;""");
    }

    // blueprint-test: S3-query.vocabulary-holds-under-parallel-renames
    @Test
    @Tag("full")
    void vocabularyHoldsUnderParallelRenames() {
        search("[0, true, true, 40]", """
                for (int n = 0; n < 40; n++) {
                    listed(n + 1, "c" + n, "name", "Haus w" + n);
                }
                AtomicInteger failed = new AtomicInteger();
                AtomicBoolean busy = new AtomicBoolean(true);
                List<Thread> writers = new ArrayList<>();
                for (int n = 0; n < 40; n++) {
                    int of = n;
                    writers.add(Thread.startVirtualThread(() -> {
                        for (int turn = 1; turn <= 11; turn++) {
                            renamed(100L * turn + of, "c" + of, turn == 11 ? "ende" + of : List.of("rot", "gelb", "blau").get((of + turn) % 3) + " w" + of);
                        }
                    }));
                }
                Thread searching = Thread.startVirtualThread(() -> {
                    while (busy.get()) {
                        try {
                            find("q=rot");
                        } catch (Exception e) {
                            failed.incrementAndGet();
                        }
                    }
                });
                for (Thread writer : writers) {
                    writer.join();
                }
                busy.set(false);
                searching.join();
                return List.of(failed.get(), vocabulary().equals(held()), held().contains("ende39"), rows().countDocuments());""");
    }

    // blueprint-test: S3-query.vocabulary-holds-under-random-failures
    @Test
    @Tag("full")
    void vocabularyHoldsUnderRandomFailures() {
        search("[]", """
                List<String> colors = List.of("rot", "gelb", "blau", "weiss", "schwarz");
                List<Object> failing = new ArrayList<>();
                for (int seed = 1; seed <= 400; seed++) {
                    Random random = new Random(seed);
                    store0().getCollection("rm_companies").deleteMany(new Document());
                    // A number that came back would let this process answer from the words of an earlier seed.
                    var words = store0().getCollection("rm_companies_vocabulary");
                    words.deleteMany(new Document("_id", new Document("$type", "string")));
                    words.updateOne(new Document("_id", 0), new Document("$inc", new Document("version", 1L)), new com.mongodb.client.model.UpdateOptions().upsert(true));
                    store0().getCollection("rm_companies_deleted").deleteMany(new Document());
                    // A call fails before it runs, or its answer is lost after it ran: then the hook runs it itself.
                    hook = (collection, method, arguments) -> {
                        double drawn;
                        synchronized (random) {
                            drawn = random.nextDouble();
                        }
                        if (collection.startsWith("rm_companies") && drawn < 0.12) {
                            if (drawn < 0.06 && method.matches("(update|replace|delete|bulk).*")) {
                                for (var each : MongoCollection.class.getMethods()) {
                                    if (each.getName().equals(method) && each.getParameterCount() == arguments.length
                                            && java.util.stream.IntStream.range(0, arguments.length).allMatch(i -> each.getParameterTypes()[i].isInstance(arguments[i]))) {
                                        each.invoke(store0().getCollection(collection), arguments);
                                        break;
                                    }
                                }
                            }
                            throw outage();
                        }
                    };
                    List<Thread> lanes = new ArrayList<>();
                    for (int lane = 0; lane < 4; lane++) {
                        String id = "c" + lane;
                        List<String> names = new ArrayList<>();
                        for (int n = 0; n < 5; n++) {
                            names.add(colors.get(random.nextInt(5)) + " " + colors.get(random.nextInt(5)));
                        }
                        int of = lane;
                        lanes.add(Thread.startVirtualThread(() -> {
                            for (int n = 0; n < names.size(); n++) {
                                for (boolean done = false; !done;) {
                                    try {
                                        if (n == 0) {
                                            listed(1 + of, id, "name", names.get(0));
                                        } else {
                                            renamed(10L * n + of, id, names.get(n));
                                        }
                                        done = true;
                                    } catch (RuntimeException again) {
                                        if (Failure.classify(again) != Failure.Kind.TRANSIENT) {
                                            throw again;
                                        }
                                    }
                                }
                            }
                        }));
                    }
                    for (Thread lane : lanes) {
                        lane.join();
                    }
                    hook = null;
                    boolean right = vocabulary().equals(held()) && rows().countDocuments() == 4;
                    for (String color : colors) {
                        Set<Object> scanned = new TreeSet<>();
                        rows().find().forEach(row -> {
                            if (Arrays.asList(row.getString("name").split(" ")).contains(color)) {
                                scanned.add(row.get("_id"));
                            }
                        });
                        right &= scanned.equals(new TreeSet<>(ids("q=" + color)));
                    }
                    if (!right) {
                        failing.add(seed);
                    }
                }
                return failing;""");
    }

    // blueprint-test: S3-query.vocabulary-is-read-once-per-version
    @Test
    void vocabularyIsReadOncePerVersion() {
        search("[1, 0, 1, 0]", """
                listed(1, "c1", "name", "Hammerwerk");
                listed(2, "c2", "name", "Hammerwerk");
                AtomicInteger reads = new AtomicInteger();
                AtomicInteger distinct = new AtomicInteger();
                hook = (collection, method, arguments) -> {
                    if (method.equals("distinct")) {
                        distinct.incrementAndGet();
                    }
                    if (collection.equals("rm_companies_vocabulary") && method.equals("find")
                            && String.valueOf(((org.bson.conversions.Bson) arguments[0]).toBsonDocument()).contains("$type")) {
                        reads.incrementAndGet();
                    }
                };
                List<Object> out = new ArrayList<>();
                for (int n = 0; n < 5; n++) {
                    find("q=hammerwerk");
                }
                out.add(reads.getAndSet(0));
                renamed(3, "c1", "Hammerwerk Hammerwerk");
                find("q=hammerwerk");
                find("q=hammer");
                out.add(reads.getAndSet(0));
                renamed(4, "c1", "Hammerwerk Neuwort");
                find("q=neuwort");
                find("q=hammerwerk");
                out.add(reads.getAndSet(0));
                out.add(distinct.get());
                return out;""");
    }

    // blueprint-test: S3-query.refused-row-write-changes-no-words
    @Test
    void refusedRowWriteChangesNoWords() {
        search("[true, true, false]", """
                listed(5, "c1", "name", "Neuwort");
                String row = rows().find().first().toJson();
                Set<String> words = vocabulary();
                listed(3, "c1", "name", "Altwort");
                return List.of(row.equals(rows().find().first().toJson()), words.equals(vocabulary()), vocabulary().contains("altwort"));""");
    }

    // blueprint-test: S3-query.failed-vocabulary-write-is-repeated
    @Test
    void failedVocabularyWriteIsRepeated() {
        search("[['transient', true, true, false], ['transient', true, true, false]]", """
                List<Object> out = new ArrayList<>();
                listed(1, "c1", "name", "alpha beta");
                long position = 1;
                for (String failing : List.of("bulkWrite", "deleteOne")) {
                    once("rm_companies_vocabulary", failing, 1, () -> {
                        throw (Exception) outage();
                    });
                    String kind = "none";
                    position++;
                    String name = "neu" + position;
                    String old = vocabulary().contains("alpha") ? "alpha" : "neu" + (position - 1);
                    try {
                        renamed(position, "c1", name);
                    } catch (RuntimeException failed) {
                        kind = Failure.classify(failed).name().toLowerCase(Locale.ROOT);
                    }
                    renamed(position, "c1", name);
                    hook = null;
                    out.add(List.of(kind, vocabulary().equals(held()), vocabulary().contains(name), vocabulary().contains(old)));
                }
                return out;""");
    }

    // ---- the search -----------------------------------------------------------------------------------------

    // blueprint-test: S3-query.narrowed-search-answers-like-a-scan
    @Test
    void narrowedSearchAnswersLikeAScan() {
        Vectors.Suite suite = Vectors.load("search");
        List<String> requests = new java.util.ArrayList<>();
        for (Object sample : (List<?>) suite.data().get("sample")) {
            Map<String, Object> place = Vectors.object(sample);
            Vectors.Case one = suite.cases().stream().filter(each -> each.id().equals(place.get("case"))).findFirst().orElseThrow();
            if (one.input().get("query").equals("find-companies")) {
                requests.add(java.util.stream.Stream.of((String) one.input().get("words"), (String) one.input().get("filter"),
                                (String) ((List<?>) Vectors.object(suite.data().get("orders")).get("find-companies")).get(((Number) place.get("order")).intValue()),
                                (String) ((List<?>) Vectors.object(suite.data().get("pages")).get("find-companies")).get(((Number) place.get("page")).intValue()))
                        .filter(part -> part != null && !part.isEmpty()).collect(java.util.stream.Collectors.joining("&")));
            }
        }
        assertThat(requests).hasSizeGreaterThan(20);
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                Drivers.answers(GeneratedApp.of("search", postgres), stores.env(), Map.of("rows", suite.data().get("rows"), "requests", requests), "[[], []]", """
                        long position = 0;
                        for (Object row : (List<?>) input.get("rows")) {
                            listed(++position, (String) ((Map<?, ?>) row).get("id"), ((Map<?, ?>) row).entrySet().stream().flatMap(e -> java.util.stream.Stream.of(e.getKey(), e.getValue())).toArray());
                        }
                        // The same engine over every whole row, without a filter or a projection of the store.
                        var field = app.search.read.listing.companies.CompaniesQueryController.class.getDeclaredField("FIND_COMPANIES");
                        field.setAccessible(true);
                        var spec = (QueryEngine.Spec) field.get(null);
                        MongoStore plain = new MongoStore(store0(), app.search.read.listing.companies.CompaniesRows.MODEL);
                        List<Map<String, Object>> all = plain.find(List.of());
                        var scan = new QueryEngine.Store() {
                            boolean fits(Map<String, Object> row, List<List<QueryEngine.Term>> filter) {
                                return filter.stream().allMatch(any -> any.stream().anyMatch(term -> {
                                    if (term.field().startsWith("_")) {
                                        return true;
                                    }
                                    Object held = row.get(term.field());
                                    return held instanceof Collection<?> many ? many.stream().anyMatch(term.values()::contains) : term.values().contains(held);
                                }));
                            }

                            @Override
                            public QueryEngine.Page page(List<List<QueryEngine.Term>> filter, List<QueryEngine.SortKey> order, long from, long size) {
                                return null;
                            }

                            @Override
                            public List<Map<String, Object>> find(List<List<QueryEngine.Term>> filter) {
                                return all.stream().filter(row -> fits(row, filter)).toList();
                            }

                            @Override
                            public List<QueryEngine.Candidate> candidates(List<List<QueryEngine.Term>> filter, Set<String> columns, Set<String> words, Set<String> keep) {
                                return find(filter).stream().map(row -> new QueryEngine.Candidate(row, null)).toList();
                            }

                            @Override
                            public List<Map<String, Object>> whole(List<QueryEngine.Candidate> page, String key) {
                                return page.stream().map(QueryEngine.Candidate::row).toList();
                            }

                            @Override
                            public Set<String> distinct(String path) {
                                return plain.distinct(path);
                            }

                            @Override
                            public boolean keepsVocabulary() {
                                return false;
                            }

                            @Override
                            public Set<String> vocabulary() {
                                return Set.of();
                            }
                        };
                        List<Object> different = new ArrayList<>();
                        List<Object> tooMany = new ArrayList<>();
                        noted = row -> row.containsKey("slug") && row.containsKey("description");
                        for (Object each : (List<?>) input.get("requests")) {
                            String request = (String) each;
                            LOADED.clear();
                            Map<String, Object> got = find(request);
                            int whole = LOADED.size();
                            Object want = JSON.readValue(JSON.writeValueAsString(QueryEngine.run(spec, QueryEngine.parameters(request), scan).body()), Object.class);
                            if (!want.equals(got)) {
                                different.add(request);
                            }
                            if (got.containsKey("items") && whole > items(got).size()) {
                                tooMany.add(request + ": " + whole);
                            }
                        }
                        return List.of(different, tooMany);""", "Companies");
            }
        }
    }

    // blueprint-test: S3-query.distance-without-near-reads-nothing
    @Test
    void distanceWithoutNearReadsNothing() {
        search("['INVALID_PARAMETER', 'near', 0]", """
                listed(1, "c1");
                READS.set(0);
                Map<?, ?> details = (Map<?, ?>) find("sort=distance").get("details");
                return List.of(details.get("errorCode"), details.get("parameter"), READS.get());""");
    }

    // blueprint-test: S3-query.nearest-page-is-right-on-ties
    @Test
    void nearestPageIsRightOnTies() {
        search("[30, true]", """
                List<String> want = new ArrayList<>();
                for (int n = 0; n < 30; n++) {
                    // The rows 10 to 19 lie within half a meter of each other, written in the opposite order of their ids.
                    int written = 29 - n;
                    double away = written < 10 || written > 19 ? written * 0.001 : 0.015 + (19 - written) * 0.00000001;
                    listed(n + 1, "c%02d".formatted(written), "lat", 51.0 + away);
                }
                for (int n = 0; n < 30; n++) {
                    want.add("c%02d".formatted(n));
                }
                List<Object> got = new ArrayList<>(ids("sort=distance&near=51,7&page=1"));
                got.addAll(ids("sort=distance&near=51,7&page=2"));
                return List.of(new HashSet<>(got).size(), got.equals(want) ? (Object) true : got);""");
    }

    // blueprint-test: R12-1.row-without-a-point-comes-last
    @Test
    void rowWithoutAPointComesLast() {
        String byDistance = "[5, ['c3', 'c1', 'c2', 'c4', 'c5'], [true, true, false, false, false], ['c3', 'c1', 'c2', 'c4', 'c5']]";
        search("[" + byDistance + ", " + byDistance + ", 5, ['c5', 'c4', 'c3', 'c2', 'c1'], [false, false, true, false, true]]", """
                listed(1, "c1", "name", "Stahl E", "lat", 51.2);
                listed(2, "c2", "name", "Stahl D");
                listed(3, "c3", "name", "Stahl C", "lat", 51.1);
                listed(4, "c4", "name", "Stahl B");
                listed(5, "c5", "name", "Stahl A");
                rows().updateOne(new Document("_id", "c2"), new Document("$unset", new Document("lat", "").append("lng", "")));
                rows().updateOne(new Document("_id", "c4"), new Document("$set", new Document("lat", null)));
                rows().updateOne(new Document("_id", "c5"), new Document("$unset", new Document("lng", "")));
                class Hits {
                    static List<Object> far(Map<String, Object> answer) {
                        return ((List<?>) answer.get("hits")).stream().map(hit -> (Object) ((Map<?, ?>) hit).containsKey("distance")).toList();
                    }
                }
                List<Object> out = new ArrayList<>();
                for (String q : List.of("", "&q=stahl")) {
                    Map<String, Object> answer = find("sort=distance&near=0.5,7&pageSize=50" + q);
                    List<Object> pages = new ArrayList<>();
                    for (int page = 1; page <= 3; page++) {
                        pages.addAll(ids("sort=distance&near=0.5,7&pageSize=2&page=" + page + q));
                    }
                    out.add(List.of(answer.get("total"), items(answer).stream().map(row -> row.get("id")).toList(), Hits.far(answer), pages));
                }
                Map<String, Object> byName = find("sort=name&near=0.5,7");
                out.add(byName.get("total"));
                out.add(items(byName).stream().map(row -> row.get("id")).toList());
                out.add(Hits.far(byName));
                return out;""");
    }

    private static final String THREE = """
            listed(1, "c1", "name", "Hammerwerk Eins", "lat", 51.1);
            listed(2, "c2", "name", "Hammerwerk Zwei", "lat", 51.2);
            listed(3, "c3", "name", "Hammerwerk Drei", "lat", 51.3);
            class Between {
                /** Runs the change after the scoring, before the rows of the page are read. */
                static Map<String, Object> page(String request, Callable<?> change) throws Exception {
                    once("rm_companies", "find", 2, change);
                    Map<String, Object> answer = find(request);
                    hook = null;
                    return answer;
                }

                static boolean hidden(Map<String, Object> answer) {
                    return items(answer).stream().anyMatch(row -> row.keySet().stream().anyMatch(name -> name.startsWith("_")));
                }
            }
            """;

    // blueprint-test: R7-5.row-that-stops-matching-leaves-the-page
    @Test
    void rowThatStopsMatchingLeavesThePage() {
        search("[['c3', 'c1'], [['name'], ['name']], 3, [{'value': 'ML', 'count': 3}], false]", THREE + """
                Map<String, Object> answer = Between.page("q=hammerwerk&districts=ML", () -> {
                    renamed(4, "c2", "Anders");
                    return 1;
                });
                return List.of(items(answer).stream().map(row -> row.get("id")).toList(),
                        ((List<?>) answer.get("hits")).stream().map(hit -> ((Map<?, ?>) hit).get("matchedIn")).toList(), answer.get("total"),
                        ((Map<?, ?>) answer.get("facets")).get("district"), Between.hidden(answer));""");
    }

    // blueprint-test: R7-5.row-that-left-the-filter-leaves-the-page
    @Test
    void rowThatLeftTheFilterLeavesThePage() {
        search("[[2, 3, [{'value': 'ML', 'count': 3}]], [2, 3, [{'value': 'ML', 'count': 3}]]]", THREE + """
                List<Object> out = new ArrayList<>();
                int position = 4;
                for (String request : List.of("q=hammerwerk&districts=ML", "sort=distance&near=51,7&districts=ML")) {
                    int at = position++;
                    Map<String, Object> answer = Between.page(request, () -> {
                        listed(at, "c2", "name", "Hammerwerk Zwei", "lat", 51.2, "district", "SP");
                        return 1;
                    });
                    out.add(List.of(items(answer).size(), answer.get("total"), ((Map<?, ?>) answer.get("facets")).get("district")));
                    listed(position++, "c2", "name", "Hammerwerk Zwei", "lat", 51.2);
                }
                return out;""");
    }

    // blueprint-test: R7-5.removed-row-leaves-the-page
    @Test
    void removedRowLeavesThePage() {
        search("[['c3', 'c1'], 'ein anderes Hammerwerk', 2, 3]", THREE + """
                Map<String, Object> answer = Between.page("q=hammerwerk&districts=ML", () -> {
                    rows().deleteOne(new Document("_id", "c2"));
                    listed(5, "c3", "name", "Hammerwerk Drei", "lat", 51.3, "description", "ein anderes Hammerwerk");
                    return 1;
                });
                return List.of(items(answer).stream().map(row -> row.get("id")).toList(), items(answer).getFirst().get("description"),
                        ((List<?>) answer.get("hits")).size(), answer.get("total"));""");
    }

    // blueprint-test: R8-13.deep-near-page-answers
    @Test
    void deepNearPageAnswers() {
        search("[[210000, 50, true], [210000, 50, true]]", """
                new Upgrade(store0()).ensureIndexes(ReadModels.ALL);
                List<Document> batch = new ArrayList<>();
                for (int n = 0; n < 210_000; n++) {
                    String id = "x".repeat(41) + "%06d".formatted(n);
                    batch.add(new Document(company(id, "lat", 51.0 + n * 0.000001)).append("_id", id).append("_position", (long) n + 1));
                    if (batch.size() == 10_000) {
                        rows().insertMany(batch);
                        batch.clear();
                    }
                }
                List<Object> out = new ArrayList<>();
                for (int page : List.of(1, 4_000)) {
                    Map<String, Object> answer = find("near=51,7&sort=distance&pageSize=50&page=" + page);
                    List<Object> want = new ArrayList<>();
                    for (int n = (page - 1) * 50; n < page * 50; n++) {
                        want.add("x".repeat(41) + "%06d".formatted(n));
                    }
                    out.add(List.of(answer.get("total"), items(answer).size(), want.equals(items(answer).stream().map(row -> row.get("id")).toList())));
                }
                return out;""");
    }

    // ---- lists ----------------------------------------------------------------------------------------------

    private static final String SCAN = """
            class Scan {
                static int bytes(String a, String b) {
                    return Arrays.compareUnsigned(a.getBytes(java.nio.charset.StandardCharsets.UTF_8), b.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }

                static int byName(String a, String b) {
                    int copies = bytes(Text.sortCopy(a), Text.sortCopy(b));
                    return copies != 0 ? copies : bytes(a, b);
                }

                /** The answer as someone reads it off all rows. */
                static Map<String, Object> of(Collection<Map<String, Object>> all, String request) {
                    Map<String, List<String>> asked = new HashMap<>();
                    for (String part : request.isEmpty() ? new String[0] : request.split("&")) {
                        asked.computeIfAbsent(part.substring(0, part.indexOf('=')), none -> new ArrayList<>()).add(part.substring(part.indexOf('=') + 1));
                    }
                    List<Map<String, Object>> fit = new ArrayList<>(all.stream()
                            .filter(row -> !asked.containsKey("districts") || asked.get("districts").contains(row.get("district")))
                            .filter(row -> !asked.containsKey("branch") || ((List<?>) row.get("branchCodes")).contains(asked.get("branch").getFirst()))
                            .filter(row -> !asked.containsKey("branches") || ((List<?>) row.get("branchCodes")).stream().anyMatch(asked.get("branches")::contains)).toList());
                    Comparator<Map<String, Object>> order = asked.getOrDefault("sort", List.of("name")).getFirst().equals("name")
                            ? (a, b) -> byName((String) a.get("name"), (String) b.get("name"))
                            : (a, b) -> bytes((String) b.get("listedOn"), (String) a.get("listedOn"));
                    fit.sort(order.thenComparing((a, b) -> bytes((String) a.get("id"), (String) b.get("id"))));
                    int size = Integer.parseInt(asked.getOrDefault("pageSize", List.of("15")).getFirst());
                    int from = (Integer.parseInt(asked.getOrDefault("page", List.of("1")).getFirst()) - 1) * size;
                    return map("total", fit.size(), "ids", fit.subList(Math.min(from, fit.size()), Math.min(from + size, fit.size())).stream().map(row -> row.get("id")).toList());
                }

                static Map<String, Object> app(String request) throws Exception {
                    return map("total", find(request).get("total"), "ids", ids(request));
                }
            }
            """;

    // blueprint-test: S3-rows.list-is-filtered-and-cut-in-the-store
    @Test
    void listIsFilteredAndCutInTheStore() {
        directory("[[true, 5], [true, true], [true, true]]", SCAN + """
                Map<String, Map<String, Object>> all = new TreeMap<>();
                for (int n = 0; n < 200; n++) {
                    String id = "c%03d".formatted(n);
                    Object[] more = {"district", List.of("ML", "SP", "OQ").get(n % 3), "branchCodes", n % 40 == 7 ? List.of("X", "25") : List.of("25"), "name", "Firma " + (n * 7 % 200)};
                    all.put(id, company(id, more));
                    listed(n + 1, id, more);
                }
                List<Object> out = new ArrayList<>();
                for (String request : List.of("branch=X", "branches=X&branches=Y", "page=2")) {
                    LOADED.clear();
                    find(request);
                    int read = LOADED.size();
                    out.add(List.of(Scan.of(all.values(), request).equals(Scan.app(request)), request.equals("branch=X") ? (Object) read : read > 0 && read <= 15));
                }
                return out;""");
    }

    // blueprint-test: S3-rows.list-answers-like-a-scan-for-every-combination
    @Test
    @Tag("full")
    void listAnswersLikeAScanForEveryCombination() {
        Vectors.Suite suite = Vectors.load("list");
        for (boolean postgres : VectorsTest.TARGETS) {
            for (Object rows : suite.data().values()) {
                try (Stores stores = Stores.fresh(postgres)) {
                    Drivers.answers(GeneratedApp.of("directory", postgres), stores.env(), Map.of("rows", rows), "[true, []]", SCAN + """
                            Map<String, Map<String, Object>> all = new TreeMap<>();
                            long position = 0;
                            Set<Object> districts = new TreeSet<>();
                            Set<Object> codes = new TreeSet<>();
                            for (Object each : (List<?>) input.get("rows")) {
                                Map<?, ?> row = (Map<?, ?>) each;
                                Object[] more = row.entrySet().stream().flatMap(e -> java.util.stream.Stream.of(e.getKey(), e.getValue())).toArray();
                                Map<String, Object> company = company((String) row.get("id"), more);
                                all.put((String) row.get("id"), company);
                                listed(++position, (String) row.get("id"), more);
                                districts.add(company.get("district"));
                                codes.addAll((List<String>) company.get("branchCodes"));
                            }
                            List<Object> different = new ArrayList<>();
                            int asked = 0;
                            List<String> filters = new ArrayList<>(List.of(""));
                            districts.stream().filter(one -> !one.equals("")).forEach(one -> filters.add("districts=" + one));
                            filters.add(districts.stream().filter(one -> !one.equals("")).map(one -> "districts=" + one).limit(2).collect(java.util.stream.Collectors.joining("&")));
                            List<String> branches = new ArrayList<>(List.of(""));
                            codes.stream().limit(6).forEach(one -> branches.addAll(List.of("branch=" + one, "branches=" + one + "&branches=none")));
                            for (String filter : filters) {
                                for (String branch : branches) {
                                    for (String sort : List.of("", "sort=name", "sort=-listedOn")) {
                                        for (String page : List.of("", "page=2", "page=9")) {
                                            for (String size : List.of("", "pageSize=1", "pageSize=3", "pageSize=50")) {
                                                String request = java.util.stream.Stream.of(filter, branch, sort, page, size).filter(part -> !part.isEmpty()).collect(java.util.stream.Collectors.joining("&"));
                                                asked++;
                                                if (!Scan.of(all.values(), request).equals(Scan.app(request))) {
                                                    different.add(request);
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            return List.of(asked > (all.isEmpty() ? 0 : 100), different);""", "Companies");
                }
            }
        }
    }

    // blueprint-test: S3-rows.page-and-total-are-one-read
    @Test
    void pageAndTotalAreOneRead() {
        directory("[20, 25]", """
                AtomicInteger next = new AtomicInteger(5);
                for (int n = 0; n < 5; n++) {
                    listed(n + 1, "c%02d".formatted(n));
                }
                new Upgrade(store0()).ensureIndexes(ReadModels.ALL);
                hook = (collection, method, arguments) -> {
                    if (collection.equals("rm_companies") && method.matches("find|aggregate|countDocuments|estimatedDocumentCount|distinct")) {
                        int n = next.getAndIncrement();
                        listed(n + 1, "c%02d".formatted(n));
                    }
                };
                int fits = 0;
                for (int n = 0; n < 20; n++) {
                    Map<String, Object> answer = find("pageSize=50");
                    fits += answer.get("total").equals(items(answer).size()) ? 1 : 0;
                }
                hook = null;
                return List.of(fits, rows().countDocuments());""");
    }

    // blueprint-test: S3-rows.row-without-position-takes-the-next-event
    @Test
    void rowWithoutPositionTakesTheNextEvent() {
        directory("['Neu', 7]", """
                listed(1, "c1");
                rows().updateOne(new Document("_id", "c1"), new Document("$unset", new Document("_position", "")));
                renamed(7, "c1", "Neu");
                Document row = rows().find().first();
                return List.of(row.get("name"), row.get("_position"));""");
    }

    // blueprint-test: R7-17.absent-parameter-skips-the-literal-comparison
    @Test
    void absentParameterSkipsTheLiteralComparison() {
        Vectors.Suite suite = Vectors.load("list-product");
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                Drivers.answers(GeneratedApp.of(Vectors.object(Vectors.object(suite.data().get("models")).get("directory")), postgres), stores.env(),
                        Map.of("rows", suite.data().get("rows")), "[24, true, ['INVALID_PARAMETER', 'size']]", ReadVectorsTest.READS + """
                        List<Object> rows = (List<Object>) input.get("rows");
                        reads.store(rows);
                        Map<String, Object> whole = (Map<String, Object>) reads.ask("filter-companies", "pageSize=24");
                        Map<String, Object> small = (Map<String, Object>) reads.ask("filter-companies", "pageSize=24&size=small");
                        Map<?, ?> refused = (Map<?, ?>) ((Map<?, ?>) reads.ask("filter-companies", "size=medium")).get("details");
                        Set<Object> want = new HashSet<>();
                        rows.forEach(row -> {
                            if (((Map<?, ?>) row).get("staff") instanceof Number staff && staff.doubleValue() < 50) {
                                want.add(((Map<?, ?>) row).get("id"));
                            }
                        });
                        Set<Object> got = new HashSet<>();
                        ((List<?>) small.get("items")).forEach(row -> got.add(((Map<?, ?>) row).get("id")));
                        return List.of(((List<?>) whole.get("items")).size(), !want.isEmpty() && want.equals(got) ? (Object) true : List.of(want, got),
                                List.of(refused.get("errorCode"), refused.get("parameter")));""");
            }
        }
    }

    // ---- deletes --------------------------------------------------------------------------------------------

    private static final String USERS = """
            class Users {
                static app.users.read.identity.users.UsersProjector projector() {
                    return new app.users.read.identity.users.UsersProjector(template());
                }

                static void registered(long position, String email) {
                    project(position, "registered", map("id", "u1", "email", email, "name", "Uwe", "status", "active"));
                }

                static void removed(long position) {
                    project(position, "removed", map("id", "u1", "email", "one@x", "status", "removed"));
                }

                static void project(long position, String type, Map<String, Object> payload) {
                    var projector = projector();
                    projector.projectUsers(JSON.convertValue(payload, projector.types().get("accounts.user." + type)), position);
                }

                static Object row() {
                    Document row = store0().getCollection("rm_users").find(new Document("_id", "u1")).first();
                    return row == null ? "none" : row.get("email");
                }

                static MongoCollection<Document> deleted() {
                    return store0().getCollection("rm_users_deleted");
                }
            }
            """;

    private static void users(String expected, String body) {
        Drivers.fresh("users", expected, USERS + body);
    }

    // blueprint-test: R7-6.deleted-row-stays-deleted
    @Test
    void deletedRowStaysDeleted() {
        users("['one@x', 'none', 'none', 'none', [['_id', 'at', 'position'], 2, true], false]", """
                List<Object> out = new ArrayList<>();
                Users.registered(1, "one@x");
                out.add(Users.row());
                Users.removed(2);
                out.add(Users.row());
                Users.registered(1, "one@x");
                out.add(Users.row());
                Users.removed(2);
                out.add(Users.row());
                Document kept = Users.deleted().find(new Document("_id", "u1")).first();
                out.add(List.of(new TreeSet<>(kept.keySet()), kept.get("position"),
                        Math.abs(java.time.Instant.parse(kept.getString("at")).toEpochMilli() - System.currentTimeMillis()) < 60_000));
                boolean email = false;
                for (String name : store0().listCollectionNames()) {
                    for (Document document : store0().getCollection(name).find()) {
                        email |= document.toJson().contains("one@x");
                    }
                }
                out.add(email);
                return out;""");
    }

    // blueprint-test: R7-6.newer-insert-writes-again
    @Test
    void newerInsertWritesAgain() {
        users("['three@x', 'three@x']", """
                Users.registered(1, "one@x");
                Users.removed(2);
                Users.registered(3, "three@x");
                Object first = Users.row();
                Users.registered(1, "one@x");
                return List.of(first, Users.row());""");
    }

    // blueprint-test: R7-6.racing-delete-wins
    @Test
    void racingDeleteWins() {
        users("[true, ['none']]", """
                Set<Object> seen = new HashSet<>();
                int places = 0;
                for (int place = 1; ; place++) {
                    store0().getCollection("rm_users").deleteMany(new Document());
                    Users.deleted().deleteMany(new Document());
                    AtomicInteger writes = new AtomicInteger();
                    int at = place;
                    hook = (collection, method, arguments) -> {
                        if (collection.equals("rm_users") && method.matches("(update|replace|insert|findOneAnd|bulk).*") && writes.incrementAndGet() == at) {
                            Users.removed(2);
                        }
                    };
                    Users.registered(1, "one@x");
                    hook = null;
                    if (writes.get() < place) {
                        break;
                    }
                    places++;
                    seen.add(Users.row());
                }
                return List.of(places >= 1, seen);""");
    }

    // blueprint-test: R8-10.redelivered-insert-removes-a-leftover-row
    @Test
    void redeliveredInsertRemovesALeftoverRow() {
        users("['one@x', 'none']", """
                Users.registered(1, "one@x");
                Document row = store0().getCollection("rm_users").find().first();
                Users.removed(2);
                store0().getCollection("rm_users").insertOne(row);
                Object leftover = Users.row();
                Users.registered(1, "one@x");
                return List.of(leftover, Users.row());""");
    }

    // blueprint-test: R8-10.old-deletes-are-forgotten
    @Test
    void oldDeletesAreForgotten() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("users", postgres);
            try (Stores stores = Stores.fresh(postgres)) {
                app.ask(stores.env(), Map.of(), "positions();\nfor (int n = 0; n < 5; n++) {\n    append(\"/row/1\", \"test.row.a\", map(\"n\", n));\n}\n"
                        + "database().getCollection(\"subscriptions\").updateOne(new Document(\"_id\", \"users_1\"), new Document(\"$set\", new Document(\"position\", 4L)));\nreturn 1;");
                var deleted = stores.database.getCollection("rm_users_deleted");
                java.time.Instant now = java.time.Instant.now();
                deleted.insertMany(List.of(new org.bson.Document("_id", "old").append("position", 3L).append("at", now.minusSeconds(90_000).toString()),
                        new org.bson.Document("_id", "young").append("position", 3L).append("at", now.minusSeconds(86_400 - 600).toString()),
                        new org.bson.Document("_id", "ahead").append("position", 999L).append("at", now.minusSeconds(90_000).toString())));
                Map<String, String> env = stores.env();
                env.put("APP_ROLE", "worker");
                try (RunningApp worker = app.start(env)) {
                    Wait.until(60, worker::output, () -> deleted.countDocuments() == 2);
                    Wait.pause(500);
                    assertThat(deleted.find().map(row -> row.getString("_id")).into(new java.util.TreeSet<>())).containsExactly("ahead", "young");
                }
            }
        }
    }

    // ---- older rows -----------------------------------------------------------------------------------------

    private static final String OLDER = """
            class Older {
                static final MongoCollection<Document> MARKS = store0().getCollection(Upgrade.MARKS);

                static Document mark() {
                    return MARKS.find(new Document("_id", "rm_companies")).first();
                }

                static boolean finished() {
                    return mark() != null && app.search.read.listing.companies.CompaniesRows.MODEL.definition().equals(mark().getString("definition")) && !mark().containsKey("upgrading");
                }

                /** Rows as a release without derived fields left them. */
                static void plant(int count) {
                    List<Document> rows = new ArrayList<>();
                    for (int n = 0; n < count; n++) {
                        String id = "c%04d".formatted(n);
                        rows.add(new Document(company(id)).append("_id", id).append("_position", 1L));
                    }
                    rows.forEach(row -> row.remove("id"));
                    rows().insertMany(rows);
                }

                static long without() {
                    return rows().countDocuments(new Document("_sort", new Document("$exists", false)));
                }

                static int read() {
                    int read = LOADED.size();
                    LOADED.clear();
                    return read;
                }

                static void upgrade() {
                    noted = row -> row.containsKey("slug");
                    LOADED.clear();
                    new Upgrade(store0()).run(List.of(app.search.read.listing.companies.CompaniesRows.MODEL));
                }
            }
            """;

    // blueprint-test: R8-2.matching-mark-reads-no-rows
    @Test
    void matchingMarkReadsNoRows() {
        search("[1250, 0, 0, true]", OLDER + """
                Older.plant(1_250);
                Older.upgrade();
                int first = Older.read();
                long without = Older.without();
                Older.upgrade();
                return List.of(first, without, Older.read(), Older.finished());""");
    }

    // blueprint-test: R8-2.interrupted-upgrade-goes-on
    @Test
    void interruptedUpgradeGoesOn() {
        search("['transient', 250, false, 250, 0, true, true]", OLDER + """
                Older.plant(1_250);
                List<String> lines = logged(Upgrade.class);
                once("rm_companies", "bulkWrite", 3, () -> {
                    throw (Exception) outage();
                });
                String kind = "none";
                try {
                    Older.upgrade();
                } catch (RuntimeException broken) {
                    kind = Failure.classify(broken).name().toLowerCase(Locale.ROOT);
                }
                hook = null;
                long left = Older.without();
                boolean finished = Older.finished();
                Older.upgrade();
                return List.of(kind, left, finished, Older.read(), Older.without(), Older.finished(), lines.stream().anyMatch(line -> line.contains("1000 rows")));""");
    }

    // blueprint-test: R8-2.other-definition-is-upgraded
    @Test
    void otherDefinitionIsUpgraded() {
        search("[true, 3, true]", OLDER + """
                for (String id : List.of("c1", "c2", "c3")) {
                    listed(1, id, "name", "Hammerwerk " + id);
                }
                List<Document> right = rows().find().sort(new Document("_id", 1)).into(new ArrayList<>());
                rows().updateMany(new Document(), new Document("$set", new Document("_sort", new Document("name", "zzz")).append("_words", new Document("name", List.of("anders")))));
                store0().getCollection("rm_companies_vocabulary").deleteMany(new Document());
                Older.MARKS.replaceOne(new Document("_id", "rm_companies"), new Document("definition", "older").append("upgrading", new Document("definition", "third").append("after", "c3")),
                        new com.mongodb.client.model.ReplaceOptions().upsert(true));
                Older.upgrade();
                return List.of(right.equals(rows().find().sort(new Document("_id", 1)).into(new ArrayList<>())) ? (Object) true
                        : List.of(right.getFirst().toJson(), rows().find().first().toJson()), ids("q=hammerwerk").size(), Older.finished());""");
    }

    // blueprint-test: R8-2.row-written-meanwhile-is-kept
    @Test
    void rowWrittenMeanwhileIsKept() {
        search("[true, 'Hammerwerk', 9, 0, ['c0001']]", OLDER + """
                listed(9, "c0001", "name", "Hammerwerk");
                Document want = rows().find().first();
                rows().deleteMany(new Document());
                store0().getCollection("rm_companies_vocabulary").deleteMany(new Document());
                Older.plant(3);
                once("rm_companies", "bulkWrite", 1, () -> {
                    listed(9, "c0001", "name", "Hammerwerk");
                    return 1;
                });
                Older.upgrade();
                hook = null;
                Document row = rows().find(new Document("_id", "c0001")).first();
                return List.of(want.equals(row), row.get("name"), row.get("_position"), Older.without(), ids("q=hammerwerk"));""");
    }

    // blueprint-test: R12-2.upgrade-of-large-rows-ends
    @Test
    void upgradeOfLargeRowsEnds() {
        search("[0, true, true, ['c0059'], 'in parts']", OLDER + """
                Older.plant(60);
                // Words of 99 letters: 400 000 characters in few enough words for the vocabulary of a test.
                for (int n = 0; n < 60; n++) {
                    StringBuilder text = new StringBuilder();
                    for (int word = 0; word < 4_000; word++) {
                        text.append("w%02dx%04dx".formatted(n, word)).append("abcdefghi".repeat(10)).append(' ');
                    }
                    rows().updateOne(new Document("_id", "c%04d".formatted(n)), new Document("$set", new Document("description", text + (n == 59 ? "zuletzt" : ""))));
                }
                // Every row that is derived has its columns gone through once.
                AtomicInteger derived = new AtomicInteger();
                AtomicInteger first = new AtomicInteger();
                ReadModel real = app.search.read.listing.companies.CompaniesRows.MODEL;
                Map<String, String> counted = new LinkedHashMap<>(real.stored()) {
                    private static final long serialVersionUID = 1L;

                    @Override
                    public void forEach(java.util.function.BiConsumer<? super String, ? super String> each) {
                        derived.incrementAndGet();
                        super.forEach(each);
                    }
                };
                once("rm_companies", "bulkWrite", 1, () -> first.getAndSet(derived.get()));
                new Upgrade(store0()).run(List.of(new ReadModel(real.collection(), real.subscription(), real.key(), counted, real.filtered(), real.sorted(), real.orders(),
                        real.search(), real.vocabulary())));
                hook = null;
                long bytes = 0;
                for (Document row : rows().find()) {
                    bytes += new org.bson.RawBsonDocument(row.get("_words", Document.class), new org.bson.codecs.DocumentCodec()).getByteBuffer().remaining();
                }
                return List.of(Older.without(), bytes > 16 * 1024 * 1024, Older.finished(), ids("q=zuletzt"),
                        first.get() > 0 && first.get() < 60 && derived.get() == 60 ? "in parts" : first + " of " + derived);""");
    }

    // blueprint-test: R7-7.older-rows-are-upgraded-at-boot
    @Test
    void olderRowsAreUpgradedAtBoot() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("search", postgres);
            try (Stores stores = Stores.fresh(postgres)) {
                String state = """
                        Map<String, Object> state = new TreeMap<>();
                        for (String name : List.of("rm_companies", "rm_companies_vocabulary", "rm_companies_tuned", "rm_companies_tuned_vocabulary")) {
                            List<Object> all = new ArrayList<>();
                            store0().getCollection(name).find(new Document("_id", new Document("$type", "string"))).sort(new Document("_id", 1)).forEach(row -> all.add(JSON.readValue(row.toJson(), Object.class)));
                            List<String> indexes = new ArrayList<>();
                            store0().getCollection(name).listIndexes().forEach(index -> indexes.add(index.get("key").toString()));
                            state.put(name, List.of(all, sorted(indexes)));
                        }
                        List<Object> answers = new ArrayList<>();
                        for (String request : List.of("q=hammerwerk", "q=giesserei", "q=zahnrad", "sort=name")) {
                            answers.add(find(request));
                        }
                        return List.of(state, answers);""";
                Map<String, String> env = stores.env();
                env.put("APP_ROLE", "all");
                try (RunningApp first = app.start(env).ready()) {
                    app.ask(stores.env(), Map.of(), """
                            long last = 0;
                            for (var each : List.of(List.of("c1", "Hammerwerk Süd"), List.of("c2", "Gießerei"), List.of("c3", "Zahnrad"))) {
                                last = append("/company/" + each.get(0), "directory.company.listed", company(each.get(0), "name", each.get(1)));
                            }
                            long head = last;
                            for (String id : List.of("companies_1", "companies_tuned_1")) {
                                if (!until(20_000, () -> Long.valueOf(head).equals(cursor().load(id)))) {
                                    throw new AssertionError(id);
                                }
                            }
                            return 1;""", "Companies");
                }
                Object before = app.ask(stores.env(), Map.of(), state, "Companies");
                for (String name : List.of("rm_companies", "rm_companies_tuned")) {
                    var rows = stores.database.getCollection(name);
                    for (org.bson.Document row : rows.find().into(new java.util.ArrayList<>())) {
                        org.bson.Document plain = new org.bson.Document();
                        row.forEach((field, value) -> {
                            if (!field.startsWith("_") || field.equals("_id") || field.equals("_position")) {
                                plain.append(field, value);
                            }
                        });
                        rows.replaceOne(new org.bson.Document("_id", row.get("_id")), plain);
                    }
                    rows.dropIndexes();
                    stores.database.getCollection(name + "_vocabulary").drop();
                }
                stores.database.getCollection("derived_fields").drop();
                try (RunningApp second = app.start(env).ready()) {
                    assertThat(second.alive()).isTrue();
                }
                assertThat(Vectors.canonical(app.ask(stores.env(), Map.of(), state, "Companies"))).isEqualTo(Vectors.canonical(before));
                Drivers.answers(app, stores.env(), Map.of(), "0", """
                        AtomicInteger writes = new AtomicInteger();
                        hook = (collection, method, arguments) -> {
                            if (collection.startsWith("rm_") && method.matches("(update|replace|insert|delete|bulk|findOneAnd).*")) {
                                writes.incrementAndGet();
                            }
                        };
                        new Upgrade(store0()).ensureIndexes(ReadModels.ALL);
                        new Upgrade(store0()).run(ReadModels.ALL);
                        return writes.get();""");
            }
        }
    }

    // blueprint-test: R8-2.two-workers-upgrade-at-once
    @Test
    void twoWorkersUpgradeAtOnce() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("search", postgres);
            try (Stores stores = Stores.fresh(postgres)) {
                app.ask(stores.env(), Map.of(), OLDER + "Older.plant(1_250);\nreturn 1;", "Companies");
                Map<String, String> env = stores.env();
                env.put("APP_ROLE", "worker");
                try (RunningApp one = app.start(env); RunningApp two = app.start(env)) {
                    one.awaitOutput("worker runs", 60);
                    two.awaitOutput("worker runs", 60);
                    assertThat(one.output() + two.output()).contains("upgrade of the rows");
                }
                Drivers.answers(app, stores.env(), Map.of(), "[0, 1250, true]", OLDER + "return List.of(Older.without(), rows().countDocuments(), Older.finished());", "Companies");
            }
        }
    }

    // blueprint-test: R8-2.api-waits-for-the-mark
    @Test
    void apiWaitsForTheMark() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("search", postgres);
            try (Stores stores = Stores.fresh(postgres)) {
                Map<String, String> env = stores.env();
                env.put("APP_ROLE", "api");
                env.put("DEV_CONSOLE", "true");
                try (RunningApp api = app.start(env).serving()) {
                    assertThat(api.get("/health").status()).isEqualTo(200);
                    for (RunningApp.Answer answer : List.of(api.get("/listing/find-companies"), api.get("/nowhere"),
                            api.post("/listing/list-company", Map.of()), api.get("/_dev/catalog"))) {
                        assertThat(answer.status()).isEqualTo(503);
                        assertThat(answer.errorCode()).isEqualTo("STARTING");
                    }
                    Map<String, String> other = stores.env();
                    other.put("APP_ROLE", "worker");
                    try (RunningApp worker = app.start(other)) {
                        worker.awaitOutput("worker runs", 60);
                        Wait.until(10, () -> "still starting", () -> api.get("/listing/find-companies").status() == 200);
                        assertThat(List.of(api.get("/health").status(), api.get("/nowhere").status(), api.post("/listing/list-company", Map.of()).status(),
                                api.get("/_dev/catalog").status())).containsExactly(200, 404, 400, 200);
                    }
                }
            }
        }
    }

    // blueprint-test: R10-23.parameter-name-is-plain-text
    @Test
    void parameterNameIsPlainText() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres); RunningApp app = querying("directory", postgres, stores, "/listing/find-companies")) {
                for (String name : List.of("__proto__", "constructor", "branch[]", "branch[$ne]", "branch.x", "$where", "")) {
                    RunningApp.Answer answer = app.get("/listing/find-companies?" + java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8) + "=x");
                    assertThat(answer.status()).as(name).isEqualTo(400);
                    assertThat(answer.errorCode()).as(name).isEqualTo("UNKNOWN_PARAMETER");
                    assertThat(Vectors.object(answer.object().get("details")).get("parameter")).isEqualTo(name);
                }
            }
        }
    }

    /** An app that serves its queries: the read models are there. */
    private static RunningApp querying(String example, boolean postgres, Stores stores, String query) {
        Map<String, String> env = stores.env();
        env.putAll(Map.of("APP_ROLE", "all", "DEV_CONSOLE", "true"));
        RunningApp app = GeneratedApp.of(example, postgres).start(env).serving();
        Wait.until(60, app::output, () -> app.get(query).status() == 200);
        return app;
    }

    // blueprint-test: R9-10.catalog-has-the-shape-of-the-proposal
    @Test
    void catalogHasTheShapeOfTheProposal() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                try (RunningApp app = querying("search", postgres, stores, "/listing/find-companies")) {
                    Map<String, Object> context = Vectors.object(((List<?>) app.get("/_dev/catalog").object().get("contexts")).getFirst());
                    List<Map<String, Object>> queries = ((List<?>) context.get("queries")).stream().map(Vectors::object).toList();
                    assertThat(Vectors.canonical(queries.get(0).get("search"))).isEqualTo(Vectors.canonical(Family.JSON.readValue("""
                            {"fields": [{"name": "name", "weight": 3}, {"name": "branchTitles", "weight": 1.5}, {"name": "city", "weight": 1},
                                {"name": "description", "weight": 1}],
                             "settings": {"search-prefix": 3, "search-typos": [5, 9], "search-second-spelling": true, "search-synonyms": [],
                                "search-stemming": "off", "search-prefixes": null},
                             "facets": ["district", "branchCodes"], "near": true}""", Object.class)));
                    assertThat(Vectors.canonical(Vectors.object(queries.get(1).get("search")).get("settings"))).isEqualTo(Vectors.canonical(Family.JSON.readValue("""
                            {"search-prefix": 4, "search-typos": [4, 8], "search-second-spelling": false,
                             "search-synonyms": [["zerspanung", ["fraesen", "drehen"]]], "search-stemming": "light",
                             "search-prefixes": ["branchTitles"]}""", Object.class)));
                    List<Map<String, Object>> readModels = ((List<?>) context.get("readModels")).stream().map(Vectors::object).toList();
                    assertThat(readModels.stream().map(model -> model.get("listPath"))).containsExactly("/listing/find-companies", "/listing/find-companies-tuned");
                    assertThat(readModels.stream().map(model -> ((List<?>) model.get("columns")).stream().map(Vectors::object)
                            .filter(column -> Boolean.TRUE.equals(column.get("identity"))).map(column -> column.get("name")).toList()))
                            .containsExactly(List.of("id"), List.of("id"));
                }
            }
        }
    }
}
