package app.todo.write.tasks.task;

import app.todo.write.tasks.task.commands.AddTaskCommand;
import app.todo.write.tasks.task.commands.RenameTaskCommand;
import app.todo.write.tasks.task.commands.SetCompletionCommand;
import app.todo.write.tasks.task.commands.DeleteTaskCommand;
import app.todo.support.IllegalTransitionException;
import app.todo.support.EventSchemas;
import app.todo.support.MalformedSubject;
import app.todo.support.Telemetry;
import app.todo.support.Write;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/tasks")
public class TaskController {

    private static final String CORRELATION_HEADER = "X-Correlation-ID";

    private final TaskCommands commands;

    public TaskController(TaskCommands commands) {
        this.commands = commands;
    }

    public record AddTaskInput(String title) {}

    public record RenameTaskInput(String id, String title) {}

    public record SetCompletionInput(String id, Boolean completed) {}

    public record DeleteTaskInput(String id) {}

    @PostMapping("/add-task")
    public Map<String, Object> addTask(
            @RequestBody Object body,
            @RequestHeader(name = CORRELATION_HEADER, required = false) String correlationId) {
        Map<String, Object> meta = metaData(correlationId);
        return Telemetry.route(Telemetry.COMMAND_ROUTER, "todo.task.add-task", String.valueOf(meta.get("correlationid")), () -> {
            AddTaskInput input = EventSchemas.input("todo.task.add-task", body, AddTaskInput.class);
            String id;
            try {
                AddTaskCommand toSend = new AddTaskCommand(Write.newId(), input.title());
                id = commands.runAddTask(toSend, meta);
            } catch (RuntimeException failure) {
                if (MalformedSubject.refused(failure)) {
                    // No aggregate can live under a subject the store refuses: answered like an unknown id.
                    throw new IllegalTransitionException("add-task", "undefined");
                }
                throw failure;
            }
            return Map.<String, Object>of("id", id);
        }, answer -> false);
    }

    @PostMapping("/rename-task")
    public Map<String, Object> renameTask(
            @RequestBody Object body,
            @RequestHeader(name = CORRELATION_HEADER, required = false) String correlationId) {
        Map<String, Object> meta = metaData(correlationId);
        return Telemetry.route(Telemetry.COMMAND_ROUTER, "todo.task.rename-task", String.valueOf(meta.get("correlationid")), () -> {
            RenameTaskInput input = EventSchemas.input("todo.task.rename-task", body, RenameTaskInput.class);
            String id;
            try {
                RenameTaskCommand toSend = new RenameTaskCommand(input.id(), input.title());
                id = commands.runRenameTask(toSend, meta);
            } catch (RuntimeException failure) {
                if (MalformedSubject.refused(failure)) {
                    // No aggregate can live under a subject the store refuses: answered like an unknown id.
                    throw new IllegalTransitionException("rename-task", "undefined");
                }
                throw failure;
            }
            return Map.<String, Object>of("id", id);
        }, answer -> false);
    }

    @PostMapping("/set-completion")
    public Map<String, Object> setCompletion(
            @RequestBody Object body,
            @RequestHeader(name = CORRELATION_HEADER, required = false) String correlationId) {
        Map<String, Object> meta = metaData(correlationId);
        return Telemetry.route(Telemetry.COMMAND_ROUTER, "todo.task.set-completion", String.valueOf(meta.get("correlationid")), () -> {
            SetCompletionInput input = EventSchemas.input("todo.task.set-completion", body, SetCompletionInput.class);
            String id;
            try {
                SetCompletionCommand toSend = new SetCompletionCommand(input.id(), input.completed());
                id = commands.runSetCompletion(toSend, meta);
            } catch (RuntimeException failure) {
                if (MalformedSubject.refused(failure)) {
                    // No aggregate can live under a subject the store refuses: answered like an unknown id.
                    throw new IllegalTransitionException("set-completion", "undefined");
                }
                throw failure;
            }
            return Map.<String, Object>of("id", id);
        }, answer -> false);
    }

    @PostMapping("/delete-task")
    public Map<String, Object> deleteTask(
            @RequestBody Object body,
            @RequestHeader(name = CORRELATION_HEADER, required = false) String correlationId) {
        Map<String, Object> meta = metaData(correlationId);
        return Telemetry.route(Telemetry.COMMAND_ROUTER, "todo.task.delete-task", String.valueOf(meta.get("correlationid")), () -> {
            DeleteTaskInput input = EventSchemas.input("todo.task.delete-task", body, DeleteTaskInput.class);
            String id;
            try {
                DeleteTaskCommand toSend = new DeleteTaskCommand(input.id());
                id = commands.runDeleteTask(toSend, meta);
            } catch (RuntimeException failure) {
                if (MalformedSubject.refused(failure)) {
                    // No aggregate can live under a subject the store refuses: answered like an unknown id.
                    throw new IllegalTransitionException("delete-task", "undefined");
                }
                throw failure;
            }
            return Map.<String, Object>of("id", id);
        }, answer -> false);
    }

    private static Map<String, Object> metaData(String correlationId) {
        String id = correlationId != null ? correlationId : Telemetry.correlationId();
        return Map.of("correlationid", id != null ? id : UUID.randomUUID().toString());
    }
}
