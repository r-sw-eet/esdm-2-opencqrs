package app.todo.write.tasks.task;

import app.todo.write.tasks.task.commands.AddTaskCommand;
import app.todo.write.tasks.task.commands.RenameTaskCommand;
import app.todo.write.tasks.task.commands.SetCompletionCommand;
import app.todo.write.tasks.task.commands.DeleteTaskCommand;
import app.todo.support.Write;
import com.opencqrs.framework.command.CommandRouter;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Runs the {@code task} commands: decide on a version, append, and decide again on a lost race. */
@Component
public class TaskCommands {

    private final CommandRouter commandRouter;

    public TaskCommands(CommandRouter commandRouter) {
        this.commandRouter = commandRouter;
    }

    public String runAddTask(AddTaskCommand toSend, Map<String, ?> meta) {
        return Write.mutate("add-task", () -> commandRouter.send(toSend, meta));
    }

    public String runRenameTask(RenameTaskCommand toSend, Map<String, ?> meta) {
        return Write.mutate("rename-task", () -> commandRouter.send(toSend, meta));
    }

    public String runSetCompletion(SetCompletionCommand toSend, Map<String, ?> meta) {
        return Write.mutate("set-completion", () -> commandRouter.send(toSend, meta));
    }

    public String runDeleteTask(DeleteTaskCommand toSend, Map<String, ?> meta) {
        return Write.mutate("delete-task", () -> commandRouter.send(toSend, meta));
    }
}
