package app.todo.read.tasks.deletedtasks;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

/** Row keys must match the {@code columns[].name} of the {@code deleted-tasks} read model in the 0004 catalog. */
@Document(collection = "rm_deleted_tasks")
public record DeletedTasksRow(@Id String id, String title) {}
