package app.todo.read.tasks.tasks;

import app.todo.support.QueryEngine;
import app.todo.support.ReadModel;
import java.util.List;

/** How the rows of {@code tasks} are stored; the columns are those of the 1003 catalog. */
public final class TasksRows {

    public static final ReadModel MODEL = new ReadModel(
            "rm_tasks",
            "tasks_1",
            "id",
            ReadModel.columns(
                    "title", "title",
                    "completed", "completed"),
            List.of("id"),
            java.util.Map.ofEntries(java.util.Map.entry("id", QueryEngine.Kind.BYTES)),
            List.of(
                    List.of(new QueryEngine.SortKey("id", false, QueryEngine.Kind.BYTES))),
            null,
            false);

    private TasksRows() {}
}
