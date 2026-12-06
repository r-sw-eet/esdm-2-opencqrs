package app.todo;

import app.todo.support.Ops;
import app.todo.support.Roles;
import app.todo.support.Failure;
import app.todo.support.Telemetry;
import app.todo.support.Worker;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** One image, two roles (APP_ROLE): the api serves HTTP, the worker runs the subscriptions; {@code ops} repairs. */
@SpringBootApplication
public class Application {

    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("ops")) {
            Ops.main(java.util.Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        Roles.atBoot();
        Telemetry.start("todo");
        SpringApplication application = new SpringApplication(Application.class);
        if (!Roles.serves()) {
            application.setWebApplicationType(WebApplicationType.NONE);
        }
        try {
            application.run(args);
        } catch (RuntimeException failed) {
            // Any bean that met a refused configuration at boot ends the process the same way.
            if (Failure.misconfigured(failed)) {
                System.exit(Worker.EXIT_CONFIG);
            }
            throw failed;
        }
    }
}
