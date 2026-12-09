package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Models.STRING;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Models.at;
import static io.github.rsweet.esdm2opencqrs.adapter.opencqrs.Models.map;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.feel.Feel;
import io.github.rsweet.esdm2opencqrs.feel.FeelException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** What the rules of a model come to in the generated app. */
class ModelRulesTest {

    // blueprint-test: P0001.transition-events-set-the-state
    @Test
    void transitionEventsSetTheState() {
        Drivers.fresh("library", "['on-loan', 'on-loan', 'overdue', 'returned']", """
                var handlers = new app.library.write.circulation.loan.LoanHandlers();
                app.library.write.circulation.loan.LoanState state = null;
                List<Object> seen = new ArrayList<>();
                for (Class<?> type : List.of(app.library.write.circulation.loan.events.LoanOpenedEvent.class, app.library.write.circulation.loan.events.LoanRenewedEvent.class,
                        app.library.write.circulation.loan.events.LoanOverdueEvent.class, app.library.write.circulation.loan.events.LoanReturnedEvent.class)) {
                    Object event = JSON.convertValue(map("id", "l1"), type);
                    state = (app.library.write.circulation.loan.LoanState) handlers.getClass().getMethod("evolve", type, app.library.write.circulation.loan.LoanState.class).invoke(handlers, event, state);
                    seen.add(state.status());
                }
                return seen;""");
    }

    // blueprint-test: R7-3.clock-texts
    @Test
    void clockTexts() {
        String clocks = """
                List<Object> out = new ArrayList<>();
                TimeZone before = TimeZone.getDefault();
                TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Auckland"));
                try {
                    out.add(java.time.ZonedDateTime.parse("2026-03-01T04:05:06.070Z").withZoneSameInstant(java.time.ZoneId.systemDefault()).getHour());
                    for (String moment : List.of("2026-03-01T04:05:06.070Z", "2026-03-01T12:30:00.000Z")) {
                        Times.clock = java.time.InstantSource.fixed(java.time.Instant.parse(moment));
                        out.add(List.of(%s, %s));
                    }
                } finally {
                    TimeZone.setDefault(before);
                }
                return out;""";
        FeelDyn values = new FeelDyn("app.library", root -> null);
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.answers(GeneratedApp.of("library", postgres), Map.of(), Map.of(),
                    "[17, ['2026-03-01', '2026-03-01T04:05:06.070Z'], ['2026-03-01', '2026-03-01T12:30:00.000Z']]",
                    clocks.formatted(values.value(Feel.parse("today()")), values.value(Feel.parse("now()"))));
        }
    }

    // blueprint-test: R7-2.default-source-is-the-domain
    @Test
    void defaultSourceIsTheDomain() {
        for (boolean postgres : VectorsTest.TARGETS) {
            try (Stores stores = Stores.fresh(postgres)) {
                GeneratedApp app = GeneratedApp.of("directory", postgres);
                Drivers.answers(app, stores.env(), Map.of(), "200", """
                        web();
                        positions();
                        return post("/listing/list-company", map("id", "c1", "slug", "c1", "name", "Firma", "district", "ML", "branchCodes", List.of(), "listedOn", "2026-01-01")).status();""");
                assertThat(stores.sources()).containsExactly("https://esdm-extensions.io/directory");
            }
        }
    }

    private static final String MORE_ROWS = """
            ---
            apiVersion: schema.esdm.io/core/v1
            kind: event
            name: renamed
            scope: { domain: accounts, boundedContext: identity, aggregate: user }
            data:
              type: object
              properties: { id: { type: string }, name: { type: string } }
              required: [id, name]
            ---
            apiVersion: schema.esdm.io/core/v1
            kind: command
            name: rename-user
            scope: { domain: accounts, boundedContext: identity, aggregate: user }
            data:
              type: object
              properties: { id: { type: string }, name: { type: string } }
              required: [id, name]
            publishes: [renamed]
            ---
            apiVersion: schema.esdm.io/core/v1
            kind: read-model
            name: removals
            scope: { domain: accounts, boundedContext: identity }
            paradigm: tabular
            schema:
              type: object
              properties: { id: { type: string }, email: { type: string } }
              required: [id, email]
            projections:
              - { boundedContext: identity, aggregate: user, event: removed, rule: Insert a row with id and email. }
            ---
            apiVersion: schema.esdm.io/core/v1
            kind: read-model
            name: names
            scope: { domain: accounts, boundedContext: identity }
            paradigm: tabular
            schema:
              type: object
              properties: { id: { type: string }, name: { type: string } }
              required: [id, name]
            projections:
              - { boundedContext: identity, aggregate: user, event: renamed, rule: Keep the row. }
              - { boundedContext: identity, aggregate: user, event: registered, rule: Keep the row. }
            """;

    // blueprint-test: R7-1.rows-follow-anchor-and-delete
    @Test
    void rowsFollowAnchorAndDelete() {
        String query = "---\napiVersion: schema.esdm.io/core/v1\nkind: query\nname: list-users\n";
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.fresh(GeneratedApp.of("users", postgres, new GeneratedApp.Edit("model/users.esdm.yaml", query, MORE_ROWS + query)),
                    "[[['u1'], [], ['u1 A']], [['u1'], [], ['u1 B']], [['u1'], [], ['u1 B']], [[], ['u1'], ['u1 B']]]", """
                    beans();
                    List<Object> seen = new ArrayList<>();
                    long position = 0;
                    List<List<Object>> given = List.of(List.of("registered", map("id", "u1", "email", "a@x", "name", "A", "status", "active")), List.of("renamed", map("id", "u1", "name", "B")),
                            List.of("renamed", map("id", "u2", "name", "C")), List.of("removed", map("id", "u1", "email", "a@x", "status", "removed")));
                    for (List<Object> each : given) {
                        Map<String, Object> payload = (Map<String, Object>) each.get(1);
                        var raw = new Subscription.Event("" + ++position, "accounts.user." + each.get(0), "/user/" + payload.get("id"), java.time.Instant.now(), map("payload", payload, Write.META, map()));
                        for (var projector : List.of(definition(app.users.read.identity.users.UsersProjector.class), definition(app.users.read.identity.removals.RemovalsProjector.class),
                                definition(app.users.read.identity.names.NamesProjector.class))) {
                            if (projector.types().containsKey(raw.type())) {
                                projector.handle(JSON.convertValue(payload, projector.types().get(raw.type())), raw);
                            }
                        }
                        List<Object> rows = new ArrayList<>();
                        for (String name : List.of("rm_users", "rm_removals", "rm_names")) {
                            rows.add(database().getCollection(name).find().sort(new Document("_id", 1))
                                    .map(row -> row.get("_id") + (name.equals("rm_names") ? " " + row.get("name") : "")).into(new ArrayList<>()));
                        }
                        seen.add(rows);
                    }
                    return seen;""");
        }
    }

    // ---- FEEL in every place ----------------------------------------------------------------------------------

    private static final List<String> OPEN_ENDS = List.of("null-plus", "count-of-null", "null-not-equals-number", "null-equals-null-field", "text-not-equal-number", "false-before-true",
            "date-time-plus-days", "date-stays-a-date", "sum-of-three-tenths");

    private record OpenEnd(int n, String expression, Map<String, Object> fields, Map<String, Object> context, Object value) {

        static OpenEnd of(int n) {
            Vectors.Case one = Vectors.load("feel").cases().stream().filter(each -> each.id().equals(OPEN_ENDS.get(n))).findFirst().orElseThrow();
            return new OpenEnd(n, (String) one.input().get("expression"), Vectors.object(one.input().get("fields")), Vectors.object(one.input().get("context")), one.expect().get("value"));
        }

        /** The expression with its names under a root ({@code event.}) or bare. */
        String under(String root) {
            return Pattern.compile("\"[^\"]*\"|\\b[a-z]+\\b").matcher(expression)
                    .replaceAll(word -> java.util.regex.Matcher.quoteReplacement(fields.containsKey(word.group()) ? root + "f" + n + word.group() : word.group()));
        }

        /** True where the case holds: the place can only answer true or false. */
        String asked(String root) {
            return value instanceof Boolean ? under(root) : "(" + under(root) + ") = " + Family.JSON.writeValueAsString(value);
        }

        boolean holds() {
            return !(value instanceof Boolean stated) || stated;
        }

        Map<String, Object> named(Map<String, Object> given) {
            Map<String, Object> out = new LinkedHashMap<>();
            given.forEach((name, each) -> out.put("f" + n + name, each));
            return out;
        }
    }

    private static Map<String, Object> values(int count) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (int n = 0; n < count; n++) {
            out.put("v" + n, Map.of());
        }
        return out;
    }

    // blueprint-test: R7-15.open-ends-hold-in-every-path
    @Test
    @SuppressWarnings("unchecked")
    void openEndsHoldInEveryPath() {
        List<OpenEnd> all = java.util.stream.IntStream.range(0, OPEN_ENDS.size()).mapToObj(OpenEnd::of).toList();
        Map<String, Object> fields = new LinkedHashMap<>();
        Map<String, Object> data = new LinkedHashMap<>();
        for (OpenEnd each : all) {
            each.named(each.fields()).forEach((name, type) -> fields.put(name, type.equals("any") ? Map.of() : Map.of("type", type)));
            data.putAll(each.named(each.context()));
        }
        Map<String, Object> values = values(all.size());
        List<Map<String, Object>> documents = new ArrayList<>(List.of(Models.aggregate("probe", fields), Models.event("probe", "probe-added", fields),
                Models.command("probe", "add-probe", "probe-added", fields), Models.aggregate("copy", values), Models.event("copy", "copy-added", values),
                Models.command("copy", "add-copy", "copy-added", values),
                Models.policy("copy-probe", at("probe", "event", "probe-added"), at("copy", "command", "add-copy"),
                        Map.of("mapping", "{ id: id, " + all.stream().map(each -> "v" + each.n() + ": " + each.under("")).collect(Collectors.joining(", ")) + " }")),
                Models.readModel("probes", Map.of("id", STRING), List.of(at("probe", "event", "probe-added", "rule", "Insert a row.")))));
        Map<String, Object> state = new LinkedHashMap<>(fields);
        state.put("done", STRING);
        state.putAll(values);
        documents.add(Models.process("values", state, at("probe", "event", "probe-added"), List.of(),
                "{ set: { " + all.stream().map(each -> "v" + each.n() + ": " + each.under("event.")).collect(Collectors.joining(", ")) + " } }", "state.done != null"));
        List<Object> admits = new ArrayList<>();
        for (OpenEnd each : all) {
            documents.add(Models.event("probe", "probe-checked" + each.n(), Map.of()));
            documents.add(Models.command("probe", "check-probe" + each.n(), "probe-checked" + each.n(), Map.of()));
            admits.add(map("command", "check-probe" + each.n(), "from", List.of("open"), "when", each.asked("")));
            documents.add(Models.boundary("limit" + each.n(), "probe", "probe-added", "count(events[" + each.asked("data.") + "]) = 1"));
            documents.add(Models.process("end" + each.n(), state, at("probe", "event", "probe-added"), List.of(),
                    "{ set: { " + fields.keySet().stream().map(name -> name + ": event." + name).collect(Collectors.joining(", ")) + " } }", each.asked("state.")));
        }
        documents.add(map("apiVersion", "schema.esdm.io/state-machine/v1", "kind", "state-machine", "name", "probe-lifecycle",
                "scope", map("domain", "lab", "boundedContext", "work", "aggregate", "probe"), "initial", "open", "states", List.of(map("name", "open")),
                "transitions", List.of(map("on", "probe-added", "to", "open")), "admits", admits));
        Map<String, Object> given = new LinkedHashMap<>(data);
        given.put("id", "p1");
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = Models.app(postgres, documents.toArray(Map[]::new));
            try (Stores stores = Stores.fresh(postgres)) {
                Map<String, Object> got = Vectors.object(app.ask(stores.env(), Map.of("data", given, "count", all.size()), """
                        web();
                        positions();
                        Map<String, Object> data = (Map<String, Object>) input.get("data");
                        int count = ((Number) input.get("count")).intValue();
                        append("/probe/p1", "lab.probe.probe-added", data);
                        List<Object> guard = new ArrayList<>();
                        List<Object> invariant = new ArrayList<>();
                        List<Object> end = new ArrayList<>();
                        var event = new ProcessManager.FeedEvent("1", 1, "lab.probe.probe-added", "2026-01-01T00:00:00.000Z", data);
                        for (int n = 0; n < count; n++) {
                            Answered answer = post("/work/check-probe" + n, map("id", "p1"));
                            guard.add(answer.status() == 200 ? (Object) true : "GUARD_VIOLATION".equals(answer.code()) ? false : answer.toString());
                            invariant.add(Boundaries.judge(new Boundaries.Instance("limit" + n, map("probe", "p1")),
                                    List.of(new Boundaries.Item("lab.probe.probe-added", data)), List.of(), List.of()) == null);
                            var manager = (ProcessManager.Definition) Class.forName("app.lab.processes.End" + n + "ProcessManager").getField("DEFINITION").get(null);
                            end.add(ProcessManager.onEvent(manager, null, event).instance().get("retired"));
                        }
                        List<Map<String, Object>> sent = new ArrayList<>();
                        var commands = new app.lab.write.work.copy.CopyCommands(null, null) {
                            @Override
                            public String runAddCopy(Object given, Map<String, ?> meta) {
                                sent.add((Map<String, Object>) given);
                                return "";
                            }
                        };
                        new app.lab.policies.CopyProbePolicy(commands).onCopyProbe(new Subscription.Event("1", "lab.probe.probe-added", "/probe/p1", java.time.Instant.now(), map("payload", data, Write.META, map())));
                        Document state = ProcessManager.onEvent(app.lab.processes.ValuesProcessManager.DEFINITION, null, event).instance().get("state", Document.class);
                        return map("guard", guard, "invariant", invariant, "end", end, "mapping", sent.getFirst(), "rule", state);"""));
                List<Object> holds = all.stream().map(each -> (Object) each.holds()).toList();
                assertThat(got.get("guard")).isEqualTo(holds);
                assertThat(got.get("invariant")).isEqualTo(holds);
                assertThat(got.get("end")).isEqualTo(holds);
                for (String place : List.of("mapping", "rule")) {
                    for (OpenEnd each : all) {
                        Object value = Vectors.object(got.get(place)).get("v" + each.n());
                        // Where a comparison gives null, a place that asks for true or false reads it as false.
                        assertThat(Vectors.canonical(value == null && each.value() instanceof Boolean ? false : value)).as(place + " " + OPEN_ENDS.get(each.n()))
                                .isEqualTo(Vectors.canonical(each.value()));
                    }
                }
            }
        }
        capitalNotIsRefusedInEveryPlace();
    }

    private static void capitalNotIsRefusedInEveryPlace() {
        for (String word : List.of("not", "NOT")) {
            Map<String, Map<String, Object>> places = new LinkedHashMap<>();
            Map<String, Object> flag = map("flag", Map.of("type", "boolean"));
            places.put("guard", map("apiVersion", "schema.esdm.io/state-machine/v1", "kind", "state-machine", "name", "probe-lifecycle",
                    "scope", map("domain", "lab", "boundedContext", "work", "aggregate", "probe"), "initial", "open", "states", List.of(map("name", "open")),
                    "transitions", List.of(map("on", "probe-added", "to", "open")), "admits",
                    List.of(map("command", "check-probe", "from", List.of("open"), "when", word + "(flag)"))));
            places.put("mapping", Models.policy("copy-probe", at("probe", "event", "probe-added"), at("copy", "command", "add-copy"), Map.of("mapping", "{ id: id, flag: " + word + "(flag) }")));
            places.put("invariant", Models.boundary("limit", "probe", "probe-added", "count(events[" + word + "(data.flag)]) = 1"));
            places.put("rule", Models.process("values", flag, at("probe", "event", "probe-added"), List.of(), "{ set: { flag: " + word + "(event.flag) } }", "state.flag = true"));
            places.put("end", Models.process("ends", flag, at("probe", "event", "probe-added"), List.of(), "{ set: { flag: event.flag } }", word + "(state.flag)"));
            places.forEach((name, place) -> {
                java.nio.file.Path folder = Models.folder(Models.aggregate("probe", flag), Models.event("probe", "probe-added", flag), Models.command("probe", "add-probe", "probe-added", flag),
                        Models.event("probe", "probe-checked", Map.of()), Models.command("probe", "check-probe", "probe-checked", Map.of()), Models.aggregate("copy", flag),
                        Models.event("copy", "copy-added", flag), Models.command("copy", "add-copy", "copy-added", flag),
                        Models.readModel("probes", Map.of("id", STRING), List.of(at("probe", "event", "probe-added", "rule", "Insert a row."))), place);
                for (boolean postgres : VectorsTest.TARGETS) {
                    GeneratorTest.Ran ran = GeneratorTest.generate(folder, postgres, "--skip-lint");
                    assertThat(List.of(ran.exit(), ran.files().isEmpty())).as(word + " in " + name + ": " + ran.output())
                            .isEqualTo(word.equals("not") ? List.of(0, false) : List.of(1, true));
                }
            });
        }
        try {
            Feel.parse("NOT(flag)");
            throw new AssertionError("NOT was parsed");
        } catch (FeelException refused) {
            assertThat(refused).hasMessageContaining("(");
        }
    }

    // ---- optional fields --------------------------------------------------------------------------------------

    private static GeneratedApp items(boolean postgres) {
        Map<String, Object> optional = map("note", STRING, "size", Map.of("type", "integer", "default", 7), "extra", Map.of());
        Map<String, Object> two = map("note", STRING, "extra", Map.of());
        Map<String, Object> rows = Models.readModel("items", new LinkedHashMap<>(Map.of("id", STRING)), List.of(at("item", "event", "item-added", "rule", "Insert a row."),
                at("item", "event", "item-changed", "rule", "Update the row.")));
        Map<String, Object> columns = Vectors.object(Vectors.object(rows.get("schema")).get("properties"));
        columns.putAll(optional);
        return Models.app(postgres, Models.aggregate("item", optional), Models.event("item", "item-added", optional), Models.command("item", "add-item", "item-added", optional),
                Models.event("item", "item-changed", optional), Models.command("item", "change-item", "item-changed", two), Models.aggregate("copy", two),
                Models.event("copy", "copy-added", two), Models.command("copy", "add-copy", "copy-added", two),
                Models.policy("copy-item", at("item", "event", "item-added"), at("copy", "command", "add-copy"), Map.of("mapping", "{ id: id, note: note, extra: extra }")),
                Models.process("copies", map("note", STRING), at("item", "event", "item-added"), List.of(at("copy", "command", "add-copy")),
                        "{ emit: { \"add-copy\": { id: event.id, note: state.note, extra: state.note } } }", "state.note = \"over\""), rows);
    }

    // blueprint-test: R8-9.absent-optional-field-is-not-stated
    @Test
    void absentOptionalFieldIsNotStated() {
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.fresh(items(postgres), "[[[null, 7, null], [null, 7, null]], [['a', 3, 'x'], ['a', 3, 'x']], [['a', 3, 'x'], ['a', 3, 'x']], [['a', 3, null], ['a', 3, null]]]", """
                    beans();
                    var projector = definition(app.lab.read.work.items.ItemsProjector.class);
                    var handlers = new app.lab.write.work.item.ItemHandlers();
                    var marshaller = bean(app.lab.config.NimbusEventDataMarshaller.class);
                    app.lab.write.work.item.ItemState state = null;
                    List<Object> seen = new ArrayList<>();
                    long position = 0;
                    for (var each : List.of(List.of("added", map()), List.of("changed", map("note", "a", "size", 3, "extra", "x")), List.of("changed", map()), List.of("changed", map("extra", null)))) {
                        Map<String, Object> payload = map("id", "i1");
                        payload.putAll((Map<String, Object>) each.get(1));
                        String type = "lab.item.item-" + each.get(0);
                        var raw = new Subscription.Event("" + ++position, type, "/item/i1", java.time.Instant.now(), map("payload", payload, Write.META, map()));
                        projector.handle(JSON.convertValue(payload, projector.types().get(type)), raw);
                        Class<?> event = projector.types().get(type);
                        state = (app.lab.write.work.item.ItemState) handlers.getClass().getMethod("evolve", event, app.lab.write.work.item.ItemState.class)
                                .invoke(handlers, marshaller.deserialize(raw.data(), event).payload(), state);
                        Document row = database().getCollection("rm_items").find(new Document("_id", "i1")).first();
                        seen.add(List.of(Arrays.asList(row.get("note"), row.get("size"), row.get("extra")), Arrays.asList(state.note(), state.size(), state.extra())));
                    }
                    return seen;""");
        }
    }

    // blueprint-test: R8-9.mapped-null-leaves-an-optional-field-out
    @Test
    void mappedNullLeavesAnOptionalFieldOut() {
        for (boolean postgres : VectorsTest.TARGETS) {
            Drivers.answers(items(postgres), Map.of(), Map.of(), "[{'id': 'i1', 'extra': null}, {'id': 'i1', 'extra': null}]", """
                    List<Object> sent = new ArrayList<>();
                    var commands = new app.lab.write.work.copy.CopyCommands(null, null) {
                        @Override
                        public String runAddCopy(Object given, Map<String, ?> meta) {
                            sent.add(given);
                            return "";
                        }
                    };
                    Map<String, Object> data = map("id", "i1", "extra", null);
                    new app.lab.policies.CopyItemPolicy(commands).onCopyItem(new Subscription.Event("1", "lab.item.item-added", "/item/i1", java.time.Instant.now(), map("payload", data, Write.META, map())));
                    sent.add(ProcessManager.onEvent(app.lab.processes.CopiesProcessManager.DEFINITION, null,
                            new ProcessManager.FeedEvent("1", 1, "lab.item.item-added", "2026-01-01T00:00:00.000Z", data)).commands().getFirst().get("data"));
                    return sent;""");
        }
    }

    // blueprint-test: R8-17.create-under-admits-is-accepted
    @Test
    void createUnderAdmitsIsAccepted() {
        for (boolean postgres : VectorsTest.TARGETS) {
            GeneratedApp app = GeneratedApp.of("library", postgres, new GeneratedApp.Edit("model/fine.statemachine.yaml", "admits:\n",
                    "admits:\n  - { command: charge-fine, from: [paid], when: \"amount > 1000000\" }\n"));
            Drivers.fresh(app, "[200, ['library.fine.fine-charged']]", """
                    web();
                    positions();
                    int status = post("/fines/charge-fine", map("loanId", "l1", "readerId", "r1", "amount", 200)).status();
                    return List.of(status, store().recent(10).stream().map(event -> event.get("event")).toList());""");
        }
    }

    // blueprint-test: S3-boundary.guard-reads-only-its-instance
    @Test
    void guardReadsOnlyItsInstance() {
        Drivers.fresh("users", "[[9, 'lost race'], [10, 'stored'], 'stored', 'stored']", """
                class Guarded {
                    static int id;

                    static void rival(String email) {
                        String rival = "r" + ++id;
                        append("/user/" + rival, "accounts.user.registered", map("id", rival, "email", email, "name", "R", "status", "active"));
                    }

                    static List<Object> after(String email, Runnable before) {
                        Map<String, Object> data = map("id", "g" + ++id, "email", email, "name", "G", "status", "active");
                        long head = store().head();
                        var guards = Boundaries.check("register-user", List.of(new Boundaries.Item("accounts.user.registered", data)), null, Map.of());
                        before.run();
                        try {
                            client().write(List.of(new com.opencqrs.esdb.client.EventCandidate("https://it", "/user/g" + id, "accounts.user.registered",
                                    Map.of("payload", data, Write.META, map()))), guards);
                            return List.of(head, "stored");
                        } catch (RuntimeException refused) {
                            return List.of(head, Store.lostRace(refused) ? "lost race" : refused.toString());
                        }
                    }
                }
                beans();
                while (store().head() == null || store().head() != 7) {
                    append("/none/0", "test.row.none", map("n", 1));
                }
                Guarded.rival("old@x");
                append("/user/r1", "accounts.user.removed", map("id", "r1", "email", "old@x", "status", "removed"));
                return List.of(Guarded.after("a@x", () -> Guarded.rival("a@x")), Guarded.after("old@x", () -> {}), Guarded.after("a1@x", () -> Guarded.rival("b@x")).get(1),
                        Guarded.after("a2@x", () -> append("/row/1", "test.row.a", map("email", "a2@x"))).get(1));""");
    }
}
