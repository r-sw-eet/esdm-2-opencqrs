package app.todo.read.tasks.deletedtasks;

import app.todo.support.MongoStore;
import app.todo.support.Telemetry;
import app.todo.support.QueryEngine;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/tasks")
public class DeletedTasksQueryController implements InitializingBean {

    private static final QueryEngine.Spec LIST_DELETED_TASKS = new QueryEngine.Spec(
                "list-deleted-tasks",
                true,
                "id",
                java.util.List.of(
                        new QueryEngine.Param("page", "integer", null, false, (Object) 1L, 1.0d, null, null, null),
                        new QueryEngine.Param("pageSize", "integer", null, false, (Object) 50L, 1.0d, 200.0d, null, null)),
                java.util.List.of(),
                QueryEngine.orderedMap(),
                null,
                java.util.List.of());

    /** Columns whose document field has another name. */
    static final Map<String, String> STORED = Map.ofEntries(java.util.Map.entry("id", "_id"));

    /** The fields this read model's queries narrow on, indexed at boot. */
    static final List<String> INDEXED = List.of();

    /** The columns every row keeps a sort copy of, so lists page in the store. */
    static final Map<String, QueryEngine.Kind> SORTED = Map.ofEntries(java.util.Map.entry("id", QueryEngine.Kind.BYTES));

    private final MongoTemplate mongo;
    private final MongoStore store;

    public DeletedTasksQueryController(MongoTemplate mongo) {
        this.mongo = mongo;
        this.store = new MongoStore(mongo.getCollection(mongo.getCollectionName(DeletedTasksRow.class)), STORED, this::decode, SORTED);
    }

    @Override
    public void afterPropertiesSet() {
        var collection = mongo.getCollection(mongo.getCollectionName(DeletedTasksRow.class));
        MongoStore.ensureIndexes(collection, INDEXED);
        MongoStore.backfillSortCopies(collection, SORTED, this::decode);
    }

    @GetMapping("/list-deleted-tasks")
    public ResponseEntity<Object> listDeletedTasks(@RequestParam MultiValueMap<String, String> request) {
        QueryEngine.Result result = Telemetry.route(Telemetry.QUERY_ROUTER, "todo.tasks.list-deleted-tasks", Telemetry.correlationId(),
                () -> QueryEngine.run(LIST_DELETED_TASKS, request, store), answer -> answer.status() >= 400);
        return ResponseEntity.status(result.status()).body(result.body());
    }

    private Map<String, Object> decode(org.bson.Document document) {
        return row(mongo.getConverter().read(DeletedTasksRow.class, document));
    }

    /** A row as the engine reads it, keyed like the catalog columns. */
    static Map<String, Object> row(DeletedTasksRow row) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", row.id());
        map.put("title", row.title());
        return map;
    }
}
