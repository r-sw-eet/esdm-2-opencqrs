package app.todo;

import app.todo.support.Ops;
import app.todo.support.Roles;
import app.todo.support.Failure;
import app.todo.support.Stop;
import app.todo.support.Telemetry;
import app.todo.support.Worker;
import java.util.Map;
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
        application.setRegisterShutdownHook(false);
        // Requests get 8 s; the feeds of a worker keep that time themselves and save their cursors after it.
        application.setDefaultProperties(Map.of("spring.lifecycle.timeout-per-shutdown-phase", Roles.serves() ? "8s" : "11s"));
        Stop stop = Stop.onSignal();
        try {
            stop.serves(application.run(args));
        } catch (RuntimeException | Error failed) {
            // Any bean that met a refused configuration at boot ends the process the same way.
            Stop.exit(failed instanceof RuntimeException && Failure.misconfigured(failed) ? Worker.EXIT_CONFIG : 1);
        }
    }
}
