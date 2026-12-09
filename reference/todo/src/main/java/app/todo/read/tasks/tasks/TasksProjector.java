package app.todo.read.tasks.tasks;

import app.todo.write.tasks.task.events.TaskAddedEvent;
import app.todo.write.tasks.task.events.TaskRenamedEvent;
import app.todo.write.tasks.task.events.TaskCompletionChangedEvent;
import app.todo.write.tasks.task.events.TaskDeletedEvent;
import app.todo.support.Rows;
import app.todo.support.Subscription;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.data.mongodb.core.MongoTemplate;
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

    private final Rows rows;

    public TasksProjector(MongoTemplate mongo) {
        this.rows = new Rows(mongo.getDb(), TasksRows.MODEL);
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
        projectTasks(event, raw.position());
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

    public void projectTasks(Object event, long position) {
        switch (event) {
            case TaskAddedEvent e -> onTaskAdded(e, position);
            case TaskRenamedEvent e -> onTaskRenamed(e, position);
            case TaskCompletionChangedEvent e -> onTaskCompletionChanged(e, position);
            case TaskDeletedEvent e -> onTaskDeleted(e, position);
            default -> {}
        }
    }

    void onTaskAdded(TaskAddedEvent event, long position) {
        Map<String, Object> columns = new LinkedHashMap<>();
        Rows.insert(columns, "title", event.title(), "");
        Rows.insert(columns, "completed", null, false);
        rows.upsert(event.id(), columns, position);
    }

    void onTaskRenamed(TaskRenamedEvent event, long position) {
        Map<String, Object> columns = new LinkedHashMap<>();
        Rows.state(columns, "title", event.title());
        rows.update(event.id(), columns, position);
    }

    void onTaskCompletionChanged(TaskCompletionChangedEvent event, long position) {
        Map<String, Object> columns = new LinkedHashMap<>();
        Rows.state(columns, "completed", event.completed());
        rows.update(event.id(), columns, position);
    }

    void onTaskDeleted(TaskDeletedEvent event, long position) {
        rows.delete(event.id(), position);
    }
}
