package app.todo.write.tasks.task;

import app.todo.support.DomainRuleException;
import app.todo.write.tasks.task.commands.AddTaskCommand;
import app.todo.write.tasks.task.commands.RenameTaskCommand;
import app.todo.write.tasks.task.commands.SetCompletionCommand;
import app.todo.write.tasks.task.commands.DeleteTaskCommand;
import app.todo.write.tasks.task.events.TaskAddedEvent;
import app.todo.write.tasks.task.events.TaskRenamedEvent;
import app.todo.write.tasks.task.events.TaskCompletionChangedEvent;
import app.todo.write.tasks.task.events.TaskDeletedEvent;
import com.opencqrs.framework.command.CommandHandlingTest;
import com.opencqrs.framework.command.CommandHandlingTestFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** One test per scenario of the {@code task-lifecycle} GWT feature. */
@CommandHandlingTest
class TaskLifecycleTest {

    @Test
    void addATask(@Autowired CommandHandlingTestFixture<AddTaskCommand> fixture) {
        fixture.given()
                .nothing()
                .when(new AddTaskCommand("11111111-1111-1111-1111-111111111111", "Buy milk"))
                .succeeds()
                .allEvents()
                .exactly(new TaskAddedEvent("11111111-1111-1111-1111-111111111111", "Buy milk"));
    }

    @Test
    void renameAnExistingTask(@Autowired CommandHandlingTestFixture<RenameTaskCommand> fixture) {
        fixture.given()
                .events(new TaskAddedEvent("11111111-1111-1111-1111-111111111111", "Buy milk"))
                .when(new RenameTaskCommand("11111111-1111-1111-1111-111111111111", "Buy oat milk"))
                .succeeds()
                .allEvents()
                .exactly(new TaskRenamedEvent("11111111-1111-1111-1111-111111111111", "Buy oat milk"));
    }

    @Test
    void completeATask(@Autowired CommandHandlingTestFixture<SetCompletionCommand> fixture) {
        fixture.given()
                .events(new TaskAddedEvent("11111111-1111-1111-1111-111111111111", "Buy milk"))
                .when(new SetCompletionCommand("11111111-1111-1111-1111-111111111111", true))
                .succeeds()
                .allEvents()
                .exactly(new TaskCompletionChangedEvent("11111111-1111-1111-1111-111111111111", true));
    }

    @Test
    void deleteATask(@Autowired CommandHandlingTestFixture<DeleteTaskCommand> fixture) {
        fixture.given()
                .events(new TaskAddedEvent("11111111-1111-1111-1111-111111111111", "Buy milk"))
                .when(new DeleteTaskCommand("11111111-1111-1111-1111-111111111111"))
                .succeeds()
                .allEvents()
                .exactly(new TaskDeletedEvent("11111111-1111-1111-1111-111111111111", "Buy milk"));
    }

    @Test
    void rejectRenamingADeletedTask(@Autowired CommandHandlingTestFixture<RenameTaskCommand> fixture) {
        fixture.given()
                .events(new TaskAddedEvent("11111111-1111-1111-1111-111111111111", "Buy milk"), new TaskDeletedEvent("11111111-1111-1111-1111-111111111111", "Buy milk"))
                .when(new RenameTaskCommand("11111111-1111-1111-1111-111111111111", "Hacked"))
                .fails()
                .throwing(DomainRuleException.class);
    }

}
