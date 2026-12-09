package app.todo.write.tasks.task;

import app.todo.write.tasks.task.commands.AddTaskCommand;
import app.todo.write.tasks.task.commands.RenameTaskCommand;
import app.todo.write.tasks.task.commands.SetCompletionCommand;
import app.todo.write.tasks.task.commands.DeleteTaskCommand;
import app.todo.write.tasks.task.events.TaskAddedEvent;
import app.todo.write.tasks.task.events.TaskRenamedEvent;
import app.todo.write.tasks.task.events.TaskCompletionChangedEvent;
import app.todo.write.tasks.task.events.TaskDeletedEvent;
import app.todo.support.IllegalTransitionException;
import com.opencqrs.framework.command.CommandEventPublisher;
import com.opencqrs.framework.command.CommandHandling;
import com.opencqrs.framework.command.SourcingMode;
import java.util.Map;
import com.opencqrs.framework.command.CommandHandlerConfiguration;
import com.opencqrs.framework.command.StateRebuilding;
import java.util.List;

/** Decide (command handling) and evolve (state rebuilding) for the {@code task} aggregate. */
@CommandHandlerConfiguration
public class TaskHandlers {

    @CommandHandling(sourcingMode = SourcingMode.NONE)
    public String decideAddTask(
            AddTaskCommand command, Map<String, ?> metaData, CommandEventPublisher<TaskState> publisher) {
        TaskAddedEvent event = new TaskAddedEvent(command.id(), command.title());
        publisher.publish(event, metaData);
        return command.id();
    }

    @CommandHandling(sourcingMode = SourcingMode.LOCAL)
    public String decideRenameTask(
            TaskState state, RenameTaskCommand command, Map<String, ?> metaData, CommandEventPublisher<TaskState> publisher) {
        admit("rename-task", state, java.util.Set.of("open"));
        TaskRenamedEvent event = new TaskRenamedEvent(command.id(), command.title());
        publisher.publish(event, metaData);
        return command.id();
    }

    @CommandHandling(sourcingMode = SourcingMode.LOCAL)
    public String decideSetCompletion(
            TaskState state, SetCompletionCommand command, Map<String, ?> metaData, CommandEventPublisher<TaskState> publisher) {
        admit("set-completion", state, java.util.Set.of("open"));
        TaskCompletionChangedEvent event = new TaskCompletionChangedEvent(command.id(), command.completed());
        publisher.publish(event, metaData);
        return command.id();
    }

    @CommandHandling(sourcingMode = SourcingMode.LOCAL)
    public String decideDeleteTask(
            TaskState state, DeleteTaskCommand command, Map<String, ?> metaData, CommandEventPublisher<TaskState> publisher) {
        admit("delete-task", state, java.util.Set.of("open"));
        TaskDeletedEvent event = new TaskDeletedEvent(command.id(), state.title() == null ? "" : state.title());
        publisher.publish(event, metaData);
        return command.id();
    }

    @StateRebuilding
    public TaskState evolve(TaskAddedEvent event, TaskState state) {
        return new TaskState(event.id(), event.title(), false, "open");
    }

    @StateRebuilding
    public TaskState evolve(TaskRenamedEvent event, TaskState state) {
        if (state == null) {
            return evolve(event, new TaskState(null, null, false, "open"));
        }
        return new TaskState(event.id(), event.title(), state.completed(), state.status());
    }

    @StateRebuilding
    public TaskState evolve(TaskCompletionChangedEvent event, TaskState state) {
        if (state == null) {
            return evolve(event, new TaskState(null, null, false, "open"));
        }
        return new TaskState(event.id(), state.title(), event.completed(), state.status());
    }

    @StateRebuilding
    public TaskState evolve(TaskDeletedEvent event, TaskState state) {
        if (state == null) {
            return evolve(event, new TaskState(null, null, false, "open"));
        }
        return new TaskState(event.id(), event.title(), state.completed(), "deleted");
    }

    /** The state the subject's events fold into, oldest first; null before the first. */
    public TaskState fold(List<?> events) {
        TaskState state = null;
        for (Object event : events) {
            state = switch (event) {
                case TaskAddedEvent e -> evolve(e, state);
                case TaskRenamedEvent e -> evolve(e, state);
                case TaskCompletionChangedEvent e -> evolve(e, state);
                case TaskDeletedEvent e -> evolve(e, state);
                default -> state;
            };
        }
        return state;
    }

    /** The subject every event of one instance is stored under. */
    public static String subject(Object id) {
        return "/task/" + id;
    }

    /** The states a command is admitted from; any other refuses it as an illegal transition. */
    public static void admit(String command, TaskState state, java.util.Set<String> from) {
        String status = state == null || state.status() == null ? "undefined" : state.status();
        if (!from.contains(status)) {
            throw new IllegalTransitionException(command, status);
        }
    }

}
