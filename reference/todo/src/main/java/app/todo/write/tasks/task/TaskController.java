package app.todo.write.tasks.task;

import app.todo.support.Body;
import app.todo.support.Write;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/tasks")
public class TaskController {

    private final TaskCommands commands;

    public TaskController(TaskCommands commands) {
        this.commands = commands;
    }

    @PostMapping("/add-task")
    public Map<String, Object> addTask(HttpServletRequest request) {
        return Map.of("id", commands.runAddTask(new Write.Outside(Body.parse(request)), Write.requested()));
    }

    @PostMapping("/rename-task")
    public Map<String, Object> renameTask(HttpServletRequest request) {
        return Map.of("id", commands.runRenameTask(new Write.Outside(Body.parse(request)), Write.requested()));
    }

    @PostMapping("/set-completion")
    public Map<String, Object> setCompletion(HttpServletRequest request) {
        return Map.of("id", commands.runSetCompletion(new Write.Outside(Body.parse(request)), Write.requested()));
    }

    @PostMapping("/delete-task")
    public Map<String, Object> deleteTask(HttpServletRequest request) {
        return Map.of("id", commands.runDeleteTask(new Write.Outside(Body.parse(request)), Write.requested()));
    }
}
