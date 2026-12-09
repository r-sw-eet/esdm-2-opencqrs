package app.todo.read.tasks.deletedtasks;

import app.todo.support.MongoStore;
import app.todo.support.QueryEngine;
import app.todo.support.Telemetry;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/tasks")
public class DeletedTasksQueryController {

    public static final QueryEngine.Spec LIST_DELETED_TASKS = new QueryEngine.Spec(
                "list-deleted-tasks",
                true,
                "id",
                java.util.List.of(
                        new QueryEngine.Param("page", "integer", null, false, (Object) 1L, 1.0d, null, null, null, null),
                        new QueryEngine.Param("pageSize", "integer", null, false, (Object) 50L, 1.0d, 200.0d, null, null, null)),
                java.util.List.of(),
                QueryEngine.orderedMap(),
                null,
                java.util.List.of());

    private final MongoStore store;

    public DeletedTasksQueryController(MongoTemplate mongo) {
        this.store = new MongoStore(mongo.getDb(), DeletedTasksRows.MODEL);
    }

    @GetMapping("/list-deleted-tasks")
    public ResponseEntity<Object> listDeletedTasks(HttpServletRequest request) {
        QueryEngine.Result result = Telemetry.route(Telemetry.QUERY_ROUTER, "todo.tasks.list-deleted-tasks", Telemetry.correlationId(),
                () -> QueryEngine.run(LIST_DELETED_TASKS, QueryEngine.parameters(request.getQueryString()), store), answer -> answer.status() >= 400);
        return ResponseEntity.status(result.status()).body(result.body());
    }
}
