package app.todo.config;

import app.todo.write.tasks.task.events.TaskAddedEvent;
import app.todo.write.tasks.task.events.TaskRenamedEvent;
import app.todo.write.tasks.task.events.TaskCompletionChangedEvent;
import app.todo.write.tasks.task.events.TaskDeletedEvent;
import com.opencqrs.framework.persistence.EventSource;
import com.opencqrs.framework.serialization.EventDataMarshaller;
import com.opencqrs.framework.types.EventTypeResolver;
import com.opencqrs.framework.types.PreconfiguredAssignableClassEventTypeResolver;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/**
 * Event wire types and envelope. The resolver map must be complete: once a custom
 * {@link EventTypeResolver} is defined there is no class-name fallback.
 */
@Configuration
public class EventTypeConfiguration {

    @Bean
    public EventTypeResolver eventTypeResolver() {
        Map<String, Class<?>> types = new LinkedHashMap<>();
        types.put("todo.task.task-added", TaskAddedEvent.class);
        types.put("todo.task.task-renamed", TaskRenamedEvent.class);
        types.put("todo.task.task-completion-changed", TaskCompletionChangedEvent.class);
        types.put("todo.task.task-deleted", TaskDeletedEvent.class);
        return new PreconfiguredAssignableClassEventTypeResolver(types);
    }

    @Bean
    public EventDataMarshaller eventDataMarshaller(ObjectMapper objectMapper, EventTypeResolver eventTypeResolver) {
        return new NimbusEventDataMarshaller(objectMapper, eventTypeResolver);
    }

    /** The family's CloudEvents source; OpenCQRS would default to {@code tag://<application name>}. */
    @Bean
    public EventSource eventSource() {
        return new EventSource("https://esdm-extensions.io/todo");
    }
}
