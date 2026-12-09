package app.todo.read.tasks.deletedtasks;

import app.todo.support.QueryEngine;
import app.todo.support.ReadModel;
import java.util.List;

/** How the rows of {@code deleted-tasks} are stored; the columns are those of the 1003 catalog. */
public final class DeletedTasksRows {

    public static final ReadModel MODEL = new ReadModel(
            "rm_deleted_tasks",
            "deleted_tasks_1",
            "id",
            ReadModel.columns(
                    "title", "title"),
            List.of(),
            java.util.Map.ofEntries(java.util.Map.entry("id", QueryEngine.Kind.BYTES)),
            List.of(
                    List.of(new QueryEngine.SortKey("id", false, QueryEngine.Kind.BYTES))),
            null,
            false);

    private DeletedTasksRows() {}
}
