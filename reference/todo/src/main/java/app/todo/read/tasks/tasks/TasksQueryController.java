package app.todo.read.tasks.tasks;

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
public class TasksQueryController {

    public static final QueryEngine.Spec LIST_TASKS = new QueryEngine.Spec(
                "list-tasks",
                true,
                "id",
                java.util.List.of(
                        new QueryEngine.Param("page", "integer", null, false, (Object) 1L, 1.0d, null, null, null, null),
                        new QueryEngine.Param("pageSize", "integer", null, false, (Object) 50L, 1.0d, 200.0d, null, null, null)),
                java.util.List.of(),
                QueryEngine.orderedMap(),
                null,
                java.util.List.of());

    public static final QueryEngine.Spec GET_TASK = new QueryEngine.Spec(
                "get-task",
                false,
                "id",
                java.util.List.of(
                        new QueryEngine.Param("id", "string", null, true, null, null, null, null, null, null)),
                java.util.List.of(
                        new QueryEngine.Constraint("key-lookup", java.util.Set.of("id"), java.util.Set.of("id"), (row, p) -> app.todo.support.Dyn.truthy(app.todo.support.Dyn.eq(app.todo.support.Dyn.get((Object) row, "id"), p.get("id"))), new QueryEngine.Narrow("id", "id", false))),
                QueryEngine.orderedMap(),
                null,
                java.util.List.of());

    private final MongoStore store;

    public TasksQueryController(MongoTemplate mongo) {
        this.store = new MongoStore(mongo.getDb(), TasksRows.MODEL);
    }

    @GetMapping("/list-tasks")
    public ResponseEntity<Object> listTasks(HttpServletRequest request) {
        QueryEngine.Result result = Telemetry.route(Telemetry.QUERY_ROUTER, "todo.tasks.list-tasks", Telemetry.correlationId(),
                () -> QueryEngine.run(LIST_TASKS, QueryEngine.parameters(request.getQueryString()), store), answer -> answer.status() >= 400);
        return ResponseEntity.status(result.status()).body(result.body());
    }

    @GetMapping("/get-task")
    public ResponseEntity<Object> getTask(HttpServletRequest request) {
        QueryEngine.Result result = Telemetry.route(Telemetry.QUERY_ROUTER, "todo.tasks.get-task", Telemetry.correlationId(),
                () -> QueryEngine.run(GET_TASK, QueryEngine.parameters(request.getQueryString()), store), answer -> answer.status() >= 400);
        return ResponseEntity.status(result.status()).body(result.body());
    }
}
