package app.todo.read.tasks.tasks;

import app.todo.write.tasks.task.events.TaskAddedEvent;
import app.todo.write.tasks.task.events.TaskRenamedEvent;
import app.todo.write.tasks.task.events.TaskCompletionChangedEvent;
import app.todo.write.tasks.task.events.TaskDeletedEvent;
import app.todo.support.Rows;
import app.todo.support.Subscription;
import org.springframework.data.mongodb.core.MongoTemplate;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Projection {@code tasks}: rows apply side by side, one row's events in stream order. */
@Component
public class TasksProjector implements Subscription.Definition {

    public static final String ID = "tasks_1";

    static final Map<String, Class<?>> TYPES = Map.ofEntries(
            Map.entry("todo.task.task-added", TaskAddedEvent.class),
            Map.entry("todo.task.task-renamed", TaskRenamedEvent.class),
            Map.entry("todo.task.task-completion-changed", TaskCompletionChangedEvent.class),
            Map.entry("todo.task.task-deleted", TaskDeletedEvent.class));

    private final Rows<TasksRow> rows;

    public TasksProjector(MongoTemplate mongo) {
        this.rows = new Rows<>(mongo, TasksRow.class);
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String formerId() {
        return "tasks";
    }

    @Override
    public Subscription.Start start() {
        return Subscription.Start.BEGINNING;
    }

    @Override
    public Map<String, Class<?>> types() {
        return TYPES;
    }

    @Override
    public Object key(Object event, Subscription.Event raw) {
        return keyTasks(event);
    }

    @Override
    public void handle(Object event, Subscription.Event raw) {
        Rows.at(raw.position(), () -> projectTasks(event));
    }

    /** The row an event touches: its lane key. */
    public static Object keyTasks(Object event) {
        return switch (event) {
            case TaskAddedEvent e -> e.id();
            case TaskRenamedEvent e -> e.id();
            case TaskCompletionChangedEvent e -> e.id();
            case TaskDeletedEvent e -> e.id();
            default -> null;
        };
    }

    public void projectTasks(Object event) {
        switch (event) {
            case TaskAddedEvent e -> onTaskAdded(e);
            case TaskRenamedEvent e -> onTaskRenamed(e);
            case TaskCompletionChangedEvent e -> onTaskCompletionChanged(e);
            case TaskDeletedEvent e -> onTaskDeleted(e);
            default -> {}
        }
    }

    void onTaskAdded(TaskAddedEvent event) {
        rows.upsert(new TasksRow(event.id(), event.title(), false));
    }

    void onTaskRenamed(TaskRenamedEvent event) {
        rows.find(event.id())
                .ifPresent(row -> rows.upsert(new TasksRow(row.id(), event.title(), row.completed())));
    }

    void onTaskCompletionChanged(TaskCompletionChangedEvent event) {
        rows.find(event.id())
                .ifPresent(row -> rows.upsert(new TasksRow(row.id(), row.title(), event.completed())));
    }

    void onTaskDeleted(TaskDeletedEvent event) {
        rows.delete(event.id());
    }

}
