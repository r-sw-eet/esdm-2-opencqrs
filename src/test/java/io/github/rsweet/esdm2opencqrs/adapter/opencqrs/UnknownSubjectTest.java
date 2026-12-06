package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.rsweet.esdm2opencqrs.adapter.Adapter;
import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A mutate on a well-formed id without events answers like nimbus: 409 ILLEGAL_TRANSITION
 * {@code <command> is not allowed while "undefined"}, never the framework's 404 SUBJECT_NOT_FOUND.
 */
class UnknownSubjectTest {

    private static final String COMMAND = """
            package com.opencqrs.framework.command;
            public interface Command {
                enum SubjectCondition { NONE, PRISTINE, EXISTS }
                String getSubject();
                default SubjectCondition getSubjectCondition() { return SubjectCondition.NONE; }
            }
            """;
    private static final String PUBLISHER = """
            package com.opencqrs.framework.command;
            public class CommandEventPublisher<S> {
                public final java.util.List<Object> published = new java.util.ArrayList<>();
                public void publish(Object event, java.util.Map<String, ?> metaData) { published.add(event); }
                public void publish(Object event, java.util.Map<String, ?> metaData,
                        java.util.List<com.opencqrs.esdb.client.Precondition> guards) { published.add(event); }
            }
            """;
    private static final Map<String, String> ANNOTATIONS = Map.of(
            "com.opencqrs.framework.command.CommandHandlerConfiguration",
            "package com.opencqrs.framework.command; public @interface CommandHandlerConfiguration {}",
            "com.opencqrs.framework.command.CommandHandling",
            "package com.opencqrs.framework.command; public @interface CommandHandling {}",
            "com.opencqrs.framework.command.StateRebuilding",
            "package com.opencqrs.framework.command; public @interface StateRebuilding {}");

    // The support classes a handler reaches through its boundary check, down to the store.
    private static final List<String> RUNTIME = List.of("Boundaries", "BoundaryGuard", "Store", "Subscription", "Registry",
            "Cursor", "Errors", "Failure", "Write", "Reaction", "Dyn", "MalformedSubject", "Roles", "Worker", "Telemetry",
            "SubscriptionIds");

    private record Case(String example, String basePackage, String aggregatePath, String commandName) {}

    // Plain mutate (directory) and a mutate a 0007 boundary checks (users).
    private static final List<Case> CASES = List.of(
            new Case("directory", "app.directory", "write/listing/company", "rename-company"),
            new Case("users", "app.users", "write/identity/user", "remove-user"));

    /** Catches an unguarded mutate emitted with EXISTS: the router refuses it as 404 before the handler runs. */
    @Test
    void noMutateAsksTheFrameworkForAnExistingSubject() {
        for (Adapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            for (Case c : CASES) {
                Map<String, String> files = generate(adapter, c);
                files.forEach((path, code) -> assertThat(code)
                        .as(adapter.getClass().getSimpleName() + " " + path)
                        .doesNotContain("SubjectCondition.EXISTS")
                        .doesNotContain("SUBJECT_NOT_FOUND"));
            }
        }
    }

    /** Runs the emitted command and handler: catches a 404 SUBJECT_NOT_FOUND or a missing absence check. */
    @Test
    void aMutateOnAnUnknownIdIsAnIllegalTransitionFromUndefined() throws Exception {
        for (Adapter adapter : List.of(new OpenCqrsAdapter(), new OpenCqrsPostgresAdapter())) {
            for (Case c : CASES) {
                String label = adapter.getClass().getSimpleName() + " " + c.commandName();
                InMemoryJava app = InMemoryJava.compile(sources(generate(adapter, c), c));
                String commandType = c.basePackage() + "." + c.aggregatePath().replace('/', '.') + ".commands."
                        + Naming.typeName(c.commandName()) + "Command";
                Class<?> command = app.type(commandType);
                Object toSend = newWithNulls(command, "00000000-0000-0000-0000-000000000000");
                assertThat(command.getMethod("getSubjectCondition").invoke(toSend).toString())
                        .as(label).isEqualTo("NONE");

                String handlersType = c.basePackage() + "." + c.aggregatePath().replace('/', '.') + "."
                        + Naming.typeName(c.aggregatePath().substring(c.aggregatePath().lastIndexOf('/') + 1))
                        + "Handlers";
                Class<?> handlers = app.type(handlersType);
                Method handle = handlerFor(handlers, command);
                Object publisher = app.type("com.opencqrs.framework.command.CommandEventPublisher")
                        .getConstructor().newInstance();
                Throwable refusal = null;
                try {
                    handle.invoke(handlers.getConstructor().newInstance(), null, toSend, Map.of(), publisher);
                } catch (InvocationTargetException e) {
                    refusal = e.getCause();
                }
                assertThat(refusal).as(label).isNotNull();
                assertThat(refusal.getClass().getSimpleName()).as(label).isEqualTo("IllegalTransitionException");
                assertThat(refusal).as(label).hasMessage(c.commandName() + " is not allowed while \"undefined\"");
                assertThat(refusal.getClass().getMethod("command").invoke(refusal)).as(label).isEqualTo(c.commandName());
                assertThat(publisher.getClass().getField("published").get(publisher)).as(label).isEqualTo(List.of());
            }
        }
    }

    private static Map<String, String> generate(Adapter adapter, Case c) {
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples", c.example(), "model")));
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("basePackage", c.basePackage());
        return adapter.generate(model, options).files();
    }

    /** The aggregate's write package plus the support classes its handler names, as compilable sources. */
    private static Map<String, String> sources(Map<String, String> files, Case c) {
        String root = "src/main/java/" + c.basePackage().replace('.', '/') + "/";
        String aggregate = root + c.aggregatePath() + "/";
        Map<String, String> sources = new LinkedHashMap<>(ANNOTATIONS);
        sources.put("org.slf4j.Logger", RuntimeHarness.SLF4J_LOGGER);
        sources.put("org.slf4j.LoggerFactory", RuntimeHarness.SLF4J_FACTORY);
        sources.put("com.opencqrs.esdb.client.ClientException", RuntimeHarness.CLIENT_EXCEPTION);
        sources.put("com.opencqrs.esdb.client.eventql.EventQuery", RuntimeHarness.EVENT_QUERY);
        sources.put("com.opencqrs.esdb.client.Precondition", RuntimeHarness.PRECONDITION);
        sources.put("com.opencqrs.esdb.client.EventCandidate", RuntimeHarness.EVENT_CANDIDATE);
        sources.put("com.opencqrs.esdb.client.EventStoreClient", RuntimeHarness.EVENT_STORE_CLIENT);
        sources.put("com.opencqrs.esdb.client.Event", RuntimeHarness.EVENT);
        sources.put("com.opencqrs.esdb.client.Option", RuntimeHarness.OPTION);
        sources.put("com.opencqrs.framework.client.ConcurrencyException", RuntimeHarness.CONCURRENCY);
        sources.put("com.opencqrs.framework.command.CommandSubjectAlreadyExistsException", RuntimeHarness.ALREADY_EXISTS);
        sources.put("com.opencqrs.framework.command.Command", COMMAND);
        sources.put("com.opencqrs.framework.command.CommandEventPublisher", PUBLISHER);
        files.forEach((path, code) -> {
            boolean write = path.startsWith(aggregate) && (path.endsWith("Handlers.java") || path.endsWith("State.java")
                    || path.contains("/commands/") || path.contains("/events/"));
            boolean support = path.startsWith(root + "support/") && RUNTIME.stream().anyMatch(name -> path.endsWith("/" + name + ".java"))
                    || path.startsWith(root + "support/") && path.endsWith("Exception.java");
            if (write || support) {
                sources.put(path.substring("src/main/java/".length(), path.length() - ".java".length()).replace('/', '.'),
                        code);
            }
        });
        return sources;
    }

    private static Object newWithNulls(Class<?> record, String id) throws Exception {
        var components = record.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = components[i].getName().equals("id") ? id : null;
        }
        return record.getDeclaredConstructor(types).newInstance(values);
    }

    private static Method handlerFor(Class<?> handlers, Class<?> command) {
        for (Method method : handlers.getMethods()) {
            if (method.getParameterCount() == 4 && method.getParameterTypes()[1] == command) {
                return method;
            }
        }
        throw new AssertionError("no handler for " + command.getSimpleName());
    }
}
