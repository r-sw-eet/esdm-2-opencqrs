package app.todo.read.tasks.deletedtasks;

import app.todo.support.MongoStore;
import org.bson.Document;
import org.springframework.data.mongodb.core.mapping.event.BeforeSaveCallback;
import org.springframework.stereotype.Component;

/** Stores the sort copies of each {@code deleted-tasks} row beside it. */
@Component
public class DeletedTasksSortCopies implements BeforeSaveCallback<DeletedTasksRow> {

    @Override
    public DeletedTasksRow onBeforeSave(DeletedTasksRow row, Document document, String collection) {
        document.put(MongoStore.SORT, MongoStore.sortCopies(DeletedTasksQueryController.SORTED, DeletedTasksQueryController.row(row)));
        return row;
    }
}
