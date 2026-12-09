package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.adapter.GeneratedProject;
import io.github.rsweet.esdm2opencqrs.model.Aggregate;
import io.github.rsweet.esdm2opencqrs.model.BoundedContext;
import io.github.rsweet.esdm2opencqrs.model.Event;
import io.github.rsweet.esdm2opencqrs.model.Field;
import io.github.rsweet.esdm2opencqrs.model.Lifecycle;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.Query;
import io.github.rsweet.esdm2opencqrs.model.ReadModel;
import io.github.rsweet.esdm2opencqrs.support.Str;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Emits a read model: how its rows are stored, the projection that writes them and the queries that read them. */
final class ReadSideEmitter {

    private static final String ENTRIES = ",\n                    ";

    private final GeneratedProject project;
    private final String basePackage;
    private final List<String> models = new ArrayList<>();

    private ReadSideEmitter(GeneratedProject project, String basePackage) {
        this.project = project;
        this.basePackage = basePackage;
    }

    static void emit(GeneratedProject project, String basePackage, Model model) {
        ReadSideEmitter emitter = new ReadSideEmitter(project, basePackage);
        for (BoundedContext context : model.boundedContexts()) {
            for (ReadModel readModel : context.readModels()) {
                emitter.storage(context, readModel);
                emitter.projector(context, readModel);
                emitter.queries(context, readModel);
            }
        }
        emitter.registry();
    }

    private String packageOf(BoundedContext context, ReadModel readModel) {
        return basePackage + ".read." + Naming.packageSegment(context.name()) + "." + Naming.packageSegment(readModel.name());
    }

    private static String storageType(ReadModel readModel) {
        return Naming.typeName(readModel.name()) + "Rows";
    }

    private static List<Query> queriesOf(BoundedContext context, ReadModel readModel) {
        return context.queries().stream().filter(query -> query.readModel().equals(readModel.name())).toList();
    }

    private void storage(BoundedContext context, ReadModel readModel) {
        String readPackage = packageOf(context, readModel);
        String type = storageType(readModel);
        String primaryKey = OpenCqrsAdapter.primaryKey(readModel);
        List<Query> queries = queriesOf(context, readModel);
        List<String> stored = new ArrayList<>();
        for (Field column : readModel.columns().fields()) {
            if (!column.name().equals(primaryKey)) {
                stored.add(Q.string(column.name()) + ", " + Q.string(Naming.memberName(column.name())));
            }
        }
        Map<String, String> sorted = QueryEmitter.sortedColumns(queries, readModel, primaryKey);
        boolean searched = !queries.isEmpty() && QueryEmitter.isSearchIndex(readModel);
        boolean vocabulary = searched;

        List<String> lines = new ArrayList<>();
        lines.add("package " + readPackage + ";");
        lines.add("");
        lines.add("import " + basePackage + ".support.QueryEngine;");
        lines.add("import " + basePackage + ".support.ReadModel;");
        lines.add("import java.util.List;");
        lines.add("");
        lines.add("/** How the rows of {@code " + readModel.name() + "} are stored; the columns are those of the 1003 catalog. */");
        lines.add("public final class " + type + " {");
        lines.add("");
        lines.add("    public static final ReadModel MODEL = new ReadModel(");
        lines.add("            " + Q.string(Naming.collection(readModel.name())) + ",");
        lines.add("            " + Q.string(Naming.projectionId(readModel.name())) + ",");
        lines.add("            " + Q.string(primaryKey) + ",");
        lines.add("            ReadModel.columns(" + (stored.isEmpty() ? "" : "\n                    " + String.join(ENTRIES, stored)) + "),");
        lines.add("            List.of(" + String.join(", ", QueryEmitter.narrowedFields(queries, readModel, primaryKey).stream()
                .map(Q::string).toList()) + "),");
        lines.add("            " + (sorted.isEmpty() ? "java.util.Map.of()" : "java.util.Map.ofEntries("
                + String.join(", ", sorted.entrySet().stream()
                        .map(e -> "java.util.Map.entry(" + Q.string(e.getKey()) + ", QueryEngine.Kind." + e.getValue() + ")").toList()) + ")") + ",");
        List<String> orders = QueryEmitter.storedOrders(queries, readModel, primaryKey);
        lines.add("            List.of(" + (orders.isEmpty() ? "" : "\n                    " + String.join(ENTRIES, orders)) + "),");
        lines.add("            " + (searched ? QueryEmitter.search(readModel) : "null") + ",");
        lines.add("            " + vocabulary + ");");
        lines.add("");
        lines.add("    private " + type + "() {}");
        lines.add("}");
        project.add(Naming.sourcePath(readPackage, type), file(lines));
        models.add(readPackage + "." + type + ".MODEL");
    }

    private void registry() {
        List<String> lines = new ArrayList<>();
        lines.add("package " + basePackage + ".support;");
        lines.add("");
        lines.add("import java.util.List;");
        lines.add("");
        lines.add("/** Every read model of the app, for what the boot does to all of them. */");
        lines.add("public final class ReadModels {");
        lines.add("");
        lines.add("    public static final List<ReadModel> ALL = List.of("
                + (models.isEmpty() ? "" : "\n            " + String.join(",\n            ", models)) + ");");
        lines.add("");
        lines.add("    private ReadModels() {}");
        lines.add("}");
        project.add(Naming.sourcePath(basePackage + ".support", "ReadModels"), file(lines));
    }

    private void projector(BoundedContext context, ReadModel readModel) {
        List<Event> events = OpenCqrsAdapter.projectedEvents(context, readModel);
        if (events.isEmpty()) {
            return;
        }
        String readPackage = packageOf(context, readModel);
        String name = Naming.typeName(readModel.name());
        String type = name + "Projector";
        Event anchor = OpenCqrsAdapter.anchorEvent(events);

        List<String> lines = new ArrayList<>();
        lines.add("package " + readPackage + ";");
        lines.add("");
        for (Event event : events) {
            lines.add("import " + basePackage + ".write." + Naming.packageSegment(event.boundedContext()) + "."
                    + Naming.packageSegment(event.aggregate()) + ".events." + Naming.typeName(event.name()) + "Event;");
        }
        lines.add("import " + basePackage + ".support.Rows;");
        lines.add("import " + basePackage + ".support.Subscription;");
        lines.add("import java.util.LinkedHashMap;");
        lines.add("import java.util.Map;");
        lines.add("import org.springframework.data.mongodb.core.MongoTemplate;");
        lines.add("import org.springframework.stereotype.Component;");
        lines.add("");
        lines.add("/** Projection {@code " + readModel.name() + "}: rows apply side by side, one row's events in stream order. */");
        lines.add("@Component");
        lines.add("public class " + type + " implements Subscription.Definition {");
        lines.add("");
        lines.add("    public static final String ID = " + Q.string(Naming.projectionId(readModel.name())) + ";");
        lines.add("");
        lines.add("    static final Map<String, Class<?>> TYPES = Map.ofEntries(");
        lines.add(String.join(",\n", events.stream()
                .map(event -> "            Map.entry(" + Q.string(event.type()) + ", " + Naming.typeName(event.name()) + "Event.class)")
                .toList()) + ");");
        lines.add("");
        lines.add("    private final Rows rows;");
        lines.add("");
        lines.add("    public " + type + "(MongoTemplate mongo) {");
        lines.add("        this.rows = new Rows(mongo.getDb(), " + storageType(readModel) + ".MODEL);");
        lines.add("    }");
        lines.add("");
        constant(lines, "String", "id", "ID");
        constant(lines, "String", "formerId", Q.string(readModel.name()));
        constant(lines, "Subscription.Start", "start", "Subscription.Start.BEGINNING");
        constant(lines, "Map<String, Class<?>>", "types", "TYPES");
        lines.add("    @Override");
        lines.add("    public Object key(Object event, Subscription.Event raw) {");
        lines.add("        return key" + name + "(event);");
        lines.add("    }");
        lines.add("");
        lines.add("    @Override");
        lines.add("    public void handle(Object event, Subscription.Event raw) {");
        lines.add("        project" + name + "(event, raw.position());");
        lines.add("    }");
        lines.add("");
        lines.add("    /** The row an event touches: its lane key. */");
        lines.add("    public static Object key" + name + "(Object event) {");
        lines.add("        return switch (event) {");
        for (Event event : events) {
            lines.add("            case " + Naming.typeName(event.name()) + "Event e -> e." + keyField(context, readModel, event) + "();");
        }
        lines.add("            default -> null;");
        lines.add("        };");
        lines.add("    }");
        lines.add("");
        lines.add("    public void project" + name + "(Object event, long position) {");
        lines.add("        switch (event) {");
        for (Event event : events) {
            lines.add("            case " + Naming.typeName(event.name()) + "Event e -> on" + Naming.typeName(event.name()) + "(e, position);");
        }
        lines.add("            default -> {}");
        lines.add("        }");
        lines.add("    }");
        for (Event event : events) {
            lines.add("");
            handler(lines, context, readModel, event, event.equals(anchor) || inserts(context, event));
        }
        lines.add("}");
        project.add(Naming.sourcePath(readPackage, type), file(lines));
    }

    private static void constant(List<String> lines, String type, String method, String value) {
        lines.add("    @Override");
        lines.add("    public " + type + " " + method + "() {");
        lines.add("        return " + value + ";");
        lines.add("    }");
        lines.add("");
    }

    /** A free-standing event that creates is the whole life of its stream, so each one inserts a row of its own. */
    private static boolean inserts(BoundedContext context, Event event) {
        Aggregate aggregate = OpenCqrsAdapter.aggregateOf(context, event.aggregate());
        return aggregate != null && aggregate.free() && event.lifecycle() == Lifecycle.CREATE;
    }

    private static String keyField(BoundedContext context, ReadModel readModel, Event event) {
        String primaryKey = OpenCqrsAdapter.primaryKey(readModel);
        return Naming.memberName(event.data().has(primaryKey) ? primaryKey : identity(context, readModel, event));
    }

    private static String identity(BoundedContext context, ReadModel readModel, Event event) {
        Aggregate aggregate = OpenCqrsAdapter.aggregateOf(context, event.aggregate());
        return aggregate == null ? OpenCqrsAdapter.primaryKey(readModel) : aggregate.identityField();
    }

    private static void handler(List<String> lines, BoundedContext context, ReadModel readModel, Event event, boolean anchor) {
        String primaryKey = OpenCqrsAdapter.primaryKey(readModel);
        String identity = identity(context, readModel, event);
        String key = "event." + keyField(context, readModel, event) + "()";
        String type = Naming.typeName(event.name());
        lines.add("    void on" + type + "(" + type + "Event event, long position) {");
        if (!anchor && event.lifecycle() == Lifecycle.DELETE) {
            lines.add("        rows.delete(" + key + ", position);");
            lines.add("    }");
            return;
        }
        lines.add("        Map<String, Object> columns = new LinkedHashMap<>();");
        for (Field column : readModel.columns().fields()) {
            if (column.name().equals(primaryKey)) {
                continue;
            }
            Field source = event.data().field(column.name());
            String value = "event." + Naming.memberName(column.name()) + "()";
            if (anchor) {
                // An absent optional field gives its own default, then the one of the column, then nothing.
                Field defaulted = source != null && source.hasDefault() ? source : column;
                String otherwise = defaulted.hasDefault() || column.required() ? JavaTypes.plainDefault(defaulted) : "null";
                lines.add("        Rows.insert(columns, " + Q.string(column.name()) + ", "
                        + (source != null || column.name().equals(identity) ? value : "null") + ", " + otherwise + ");");
            } else if (source != null && !column.name().equals(identity)) {
                lines.add("        Rows.state(columns, " + Q.string(column.name()) + ", " + value + ");");
            }
        }
        lines.add("        rows." + (anchor ? "upsert" : "update") + "(" + key + ", columns, position);");
        lines.add("    }");
    }

    private void queries(BoundedContext context, ReadModel readModel) {
        List<Query> queries = queriesOf(context, readModel);
        if (queries.isEmpty()) {
            return;
        }
        String readPackage = packageOf(context, readModel);
        String type = Naming.typeName(readModel.name()) + "QueryController";
        List<String> lines = new ArrayList<>();
        lines.add("package " + readPackage + ";");
        lines.add("");
        lines.add("import " + basePackage + ".support.MongoStore;");
        lines.add("import " + basePackage + ".support.QueryEngine;");
        lines.add("import " + basePackage + ".support.Telemetry;");
        lines.add("import jakarta.servlet.http.HttpServletRequest;");
        lines.add("import org.springframework.data.mongodb.core.MongoTemplate;");
        lines.add("import org.springframework.http.ResponseEntity;");
        lines.add("import org.springframework.web.bind.annotation.GetMapping;");
        lines.add("import org.springframework.web.bind.annotation.RequestMapping;");
        lines.add("import org.springframework.web.bind.annotation.RestController;");
        lines.add("");
        lines.add("@RestController");
        lines.add("@RequestMapping(\"/" + context.name() + "\")");
        lines.add("public class " + type + " {");
        for (Query query : queries) {
            lines.add("");
            lines.add("    public static final QueryEngine.Spec " + Str.constant(query.name()) + " = "
                    + QueryEmitter.spec(query, readModel, OpenCqrsAdapter.primaryKey(readModel), basePackage) + ";");
        }
        lines.add("");
        lines.add("    private final MongoStore store;");
        lines.add("");
        lines.add("    public " + type + "(MongoTemplate mongo) {");
        lines.add("        this.store = new MongoStore(mongo.getDb(), " + storageType(readModel) + ".MODEL);");
        lines.add("    }");
        for (Query query : queries) {
            lines.add("");
            lines.add("    @GetMapping(\"/" + query.name() + "\")");
            lines.add("    public ResponseEntity<Object> " + Naming.memberName(query.name())
                    + "(HttpServletRequest request) {");
            // A refused parameter is a routing error of the query, as a thrown one is.
            lines.add("        QueryEngine.Result result = Telemetry.route(Telemetry.QUERY_ROUTER, "
                    + Q.string(context.domain() + "." + context.name() + "." + query.name()) + ", Telemetry.correlationId(),");
            lines.add("                () -> QueryEngine.run(" + Str.constant(query.name())
                    + ", QueryEngine.parameters(request.getQueryString()), store), answer -> answer.status() >= 400);");
            lines.add("        return ResponseEntity.status(result.status()).body(result.body());");
            lines.add("    }");
        }
        lines.add("}");
        project.add(Naming.sourcePath(readPackage, type), file(lines));
    }

    private static String file(List<String> lines) {
        return String.join("\n", lines) + "\n";
    }
}
