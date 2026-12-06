package app.todo.read.tasks.tasks;

import app.todo.support.MongoStore;
import org.bson.Document;
import org.springframework.data.mongodb.core.mapping.event.BeforeSaveCallback;
import org.springframework.stereotype.Component;

/** Stores the sort copies of each {@code tasks} row beside it. */
@Component
public class TasksSortCopies implements BeforeSaveCallback<TasksRow> {

    @Override
    public TasksRow onBeforeSave(TasksRow row, Document document, String collection) {
        document.put(MongoStore.SORT, MongoStore.sortCopies(TasksQueryController.SORTED, TasksQueryController.row(row)));
        return row;
    }
}
