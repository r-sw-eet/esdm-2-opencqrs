package app.todo.write.tasks.task;

import app.todo.write.tasks.task.commands.AddTaskCommand;
import app.todo.write.tasks.task.commands.RenameTaskCommand;
import app.todo.write.tasks.task.commands.SetCompletionCommand;
import app.todo.write.tasks.task.commands.DeleteTaskCommand;
import app.todo.support.IllegalTransitionException;
import app.todo.support.Store;
import app.todo.support.Telemetry;
import app.todo.support.Write;
import com.opencqrs.framework.command.CommandRouter;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;

/** Runs the {@code task} commands, whoever sends them: check, decide on a version, append. */
@Component
public class TaskCommands {

    private final CommandRouter commandRouter;
    private final Store store;

    public TaskCommands(CommandRouter commandRouter, Store store) {
        this.commandRouter = commandRouter;
        this.store = store;
    }

    public String runAddTask(Object data, Map<String, ?> meta) {
        return Telemetry.route(AddTaskCommand.TYPE, meta, () -> {
            AddTaskCommand command = AddTaskCommand.of(data, meta);
            return Write.create(this::events, command, meta, command.id(), () -> commandRouter.send(command, meta));
        });
    }

    public String runRenameTask(Object data, Map<String, ?> meta) {
        return Telemetry.route(RenameTaskCommand.TYPE, meta, () -> {
            RenameTaskCommand command = RenameTaskCommand.of(data, meta);
            if (command.id().isEmpty()) {
                throw new IllegalTransitionException("rename-task", "undefined");
            }
            return Write.mutate("rename-task", this::events, command, meta, command.id(), () -> commandRouter.send(command, meta));
        });
    }

    public String runSetCompletion(Object data, Map<String, ?> meta) {
        return Telemetry.route(SetCompletionCommand.TYPE, meta, () -> {
            SetCompletionCommand command = SetCompletionCommand.of(data, meta);
            if (command.id().isEmpty()) {
                throw new IllegalTransitionException("set-completion", "undefined");
            }
            return Write.mutate("set-completion", this::events, command, meta, command.id(), () -> commandRouter.send(command, meta));
        });
    }

    public String runDeleteTask(Object data, Map<String, ?> meta) {
        return Telemetry.route(DeleteTaskCommand.TYPE, meta, () -> {
            DeleteTaskCommand command = DeleteTaskCommand.of(data, meta);
            if (command.id().isEmpty()) {
                throw new IllegalTransitionException("delete-task", "undefined");
            }
            return Write.mutate("delete-task", this::events, command, meta, command.id(), () -> commandRouter.send(command, meta));
        });
    }

    private void events(String subject, Consumer<Map<String, ?>> each) {
        store.load(subject).forEach(stored -> each.accept(stored.data()));
    }
}
