package app.todo.dev;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Holds where DEV_CONSOLE is exactly {@code true}: the routes and the CORS headers of the domain console. */
public class DevConsole implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return "true".equals(context.getEnvironment().getProperty("DEV_CONSOLE"));
    }
}
