package app.todo.write.tasks.task.commands;

import app.todo.support.Dyn;
import app.todo.support.EventSchemas;
import app.todo.support.Write;
import com.opencqrs.framework.command.Command;
import java.util.Map;

public record AddTaskCommand(String id, String title) implements Command {

    public static final String TYPE = "todo.task.add-task";

    /** The command its data asks for; the metadata fixes the identity a create mints. */
    public static AddTaskCommand of(Object data, Map<String, ?> meta) {
        Map<String, Object> given = EventSchemas.input(TYPE, data);
        return new AddTaskCommand(
                Write.mintedId(meta),
                Dyn.asString(given.get("title")));
    }

    @Override
    public String getSubject() {
        return "/task/" + id;
    }

    @Override
    public SubjectCondition getSubjectCondition() {
        return SubjectCondition.PRISTINE;
    }
}
