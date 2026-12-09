package app.todo.support;

import java.util.List;

/** Every read model of the app, for what the boot does to all of them. */
public final class ReadModels {

    public static final List<ReadModel> ALL = List.of(
            app.todo.read.tasks.tasks.TasksRows.MODEL,
            app.todo.read.tasks.deletedtasks.DeletedTasksRows.MODEL);

    private ReadModels() {}
}
