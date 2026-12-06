package app.todo.write.tasks.task.commands;

import com.opencqrs.framework.command.Command;

public record SetCompletionCommand(String id, Boolean completed) implements Command {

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
