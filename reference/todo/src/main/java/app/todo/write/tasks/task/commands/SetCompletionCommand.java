package app.todo.write.tasks.task.commands;

import app.todo.support.Dyn;
import app.todo.support.EventSchemas;
import app.todo.support.Write;
import com.opencqrs.framework.command.Command;
import java.util.Map;

public record SetCompletionCommand(String id, Boolean completed) implements Command {

    public static final String TYPE = "todo.task.set-completion";

    /** The command its data asks for; the metadata fixes the identity a create mints. */
    public static SetCompletionCommand of(Object data, Map<String, ?> meta) {
        Map<String, Object> given = EventSchemas.input(TYPE, data);
        return new SetCompletionCommand(
                Write.subjectId(given.get("id")),
                Dyn.asBoolean(given.get("completed")));
    }

    @Override
    public String getSubject() {
        return "/task/" + id;
    }

    // No EXISTS condition: the handler refuses an unknown subject as an illegal transition
    // from "undefined", the family answer, rather than the framework's 404.

    @Override
    public SubjectCondition getSubjectCondition() {
        return SubjectCondition.NONE;
    }
}
