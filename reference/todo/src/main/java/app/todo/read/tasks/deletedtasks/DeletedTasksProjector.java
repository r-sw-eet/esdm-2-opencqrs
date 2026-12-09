package app.todo.read.tasks.deletedtasks;

import app.todo.write.tasks.task.events.TaskDeletedEvent;
import app.todo.support.Rows;
import app.todo.support.Subscription;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

/** Projection {@code deleted-tasks}: rows apply side by side, one row's events in stream order. */
@Component
public class DeletedTasksProjector implements Subscription.Definition {

    public static final String ID = "deleted_tasks_1";

    static final Map<String, Class<?>> TYPES = Map.ofEntries(
            Map.entry("todo.task.task-deleted", TaskDeletedEvent.class));

    private final Rows rows;

    public DeletedTasksProjector(MongoTemplate mongo) {
        this.rows = new Rows(mongo.getDb(), DeletedTasksRows.MODEL);
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String formerId() {
        return "deleted-tasks";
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
        return keyDeletedTasks(event);
    }

    @Override
    public void handle(Object event, Subscription.Event raw) {
        projectDeletedTasks(event, raw.position());
    }

    /** The row an event touches: its lane key. */
    public static Object keyDeletedTasks(Object event) {
        return switch (event) {
            case TaskDeletedEvent e -> e.id();
            default -> null;
        };
    }

    public void projectDeletedTasks(Object event, long position) {
        switch (event) {
            case TaskDeletedEvent e -> onTaskDeleted(e, position);
            default -> {}
        }
    }

    void onTaskDeleted(TaskDeletedEvent event, long position) {
        Map<String, Object> columns = new LinkedHashMap<>();
        Rows.insert(columns, "title", event.title(), "");
        rows.upsert(event.id(), columns, position);
    }
}
