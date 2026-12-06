package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.github.rsweet.esdm2opencqrs.model.DocumentLoader;
import io.github.rsweet.esdm2opencqrs.model.Model;
import io.github.rsweet.esdm2opencqrs.model.ModelFactory;
import io.github.rsweet.esdm2opencqrs.model.Wiring;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Compiles the emitted subscription runtime (package {@code t.support}) with stand-ins for the framework and
 * the logger, so a test drives the real runtime classes against real stores without a Spring context.
 */
final class RuntimeHarness {

    static final String SLF4J_LOGGER = "package org.slf4j; public interface Logger {"
            + " void info(String f, Object... a); void warn(String f, Object... a); void error(String f, Object... a);"
            + " void debug(String f, Object... a); }";
    // Error lines are kept (format and arguments), so a test can see what an operator would be alerted with.
    static final String SLF4J_FACTORY = "package org.slf4j; public final class LoggerFactory {"
            + " public static final java.util.List<String> ERRORS = new java.util.concurrent.CopyOnWriteArrayList<>();"
            + " public static Logger getLogger(Class<?> c) { return new Logger() {"
            + " public void info(String f, Object... a) {} public void warn(String f, Object... a) {}"
            + " public void error(String f, Object... a) { ERRORS.add(f + \" \" + java.util.Arrays.toString(a)); }"
            + " public void debug(String f, Object... a) {} }; } }";
    static final String CLIENT_EXCEPTION = """
            package com.opencqrs.esdb.client;
            public abstract class ClientException extends RuntimeException {
                public static class InterruptedException extends ClientException {
                    public InterruptedException(String message, Throwable cause) { super(message, cause); }
                }
                public ClientException(String message) { super(message); }
                public ClientException(String message, Throwable cause) { super(message, cause); }
                public static class InvalidUsageException extends ClientException {
                    public InvalidUsageException(String message) { super(message); }
                }
                public static class TransportException extends ClientException {
                    public TransportException(String message) { super(message); }
                    public TransportException(String message, Throwable cause) { super(message, cause); }
                }
                public static class HttpException extends ClientException {
                    private final int statusCode;
                    public HttpException(String message, int statusCode) { super(message); this.statusCode = statusCode; }
                    public int getStatusCode() { return statusCode; }
                    public static class HttpClientException extends HttpException {
                        public HttpClientException(String message, int statusCode) { super(message, statusCode); }
                    }
                    public static class HttpServerException extends HttpException {
                        public HttpServerException(String message, int statusCode) { super(message, statusCode); }
                    }
                }
            }
            """;
    static final String EVENT_QUERY = "package com.opencqrs.esdb.client.eventql; public record EventQuery(String queryString) {}";
    static final String PRECONDITION = """
            package com.opencqrs.esdb.client;
            public sealed interface Precondition {
                record SubjectIsPristine(String subject) implements Precondition {}
                record SubjectIsPopulated(String subject) implements Precondition {}
                record SubjectIsOnEventId(String subject, String eventId) implements Precondition {}
                record EventQlQueryIsTrue(com.opencqrs.esdb.client.eventql.EventQuery query) implements Precondition {}
            }
            """;
    static final String EVENT = """
            package com.opencqrs.esdb.client;
            public record Event(String source, String subject, String type, java.util.Map<String, ?> data,
                    String specVersion, String id, java.time.Instant time, String dataContentType,
                    String hash, String predecessorHash) {}
            """;
    static final String EVENT_CANDIDATE = "package com.opencqrs.esdb.client;"
            + " public record EventCandidate(String source, String subject, String type, java.util.Map<String, ?> data) {}";
    static final String EVENT_STORE_CLIENT = """
            package com.opencqrs.esdb.client;
            public interface EventStoreClient {
                java.util.List<Event> write(java.util.List<EventCandidate> c, java.util.List<Precondition> p);
                void read(String s, java.util.Set<Option> o, java.util.function.Consumer<Event> e);
                void observe(String s, java.util.Set<Option> o, java.util.function.Consumer<Event> e);
            }
            """;
    static final String OPTION = """
            package com.opencqrs.esdb.client;
            public sealed interface Option {
                record LowerBoundInclusive(String id) implements Option {}
                record LowerBoundExclusive(String id) implements Option {}
                record UpperBoundInclusive(String id) implements Option {}
                record UpperBoundExclusive(String id) implements Option {}
                record FromLatestEvent(String subject, String type, IfEventIsMissing ifEventIsMissing) implements Option {
                    public enum IfEventIsMissing { READ_NOTHING, READ_EVERYTHING }
                }
                record Recursive() implements Option {}
                record Order(Type type) implements Option {
                    public enum Type { CHRONOLOGICAL, ANTICHRONOLOGICAL }
                }
            }
            """;
    static final String CONCURRENCY = "package com.opencqrs.framework.client;"
            + " public class ConcurrencyException extends RuntimeException {"
            + " public ConcurrencyException(String m) { super(m); }"
            + " public ConcurrencyException(String m, Throwable c) { super(m, c); } }";
    static final String COMMAND = """
            package com.opencqrs.framework.command;
            public interface Command {
                enum SubjectCondition { NONE, PRISTINE, EXISTS }
                String getSubject();
                default SubjectCondition getSubjectCondition() { return SubjectCondition.NONE; }
            }
            """;
    static final String ALREADY_EXISTS = "package com.opencqrs.framework.command;"
            + " public class CommandSubjectAlreadyExistsException extends RuntimeException {"
            + " private final Command command;"
            + " public CommandSubjectAlreadyExistsException(String m, Command c) { super(m); command = c; }"
            + " public Command getCommand() { return command; } }";

    private RuntimeHarness() {}

    static Map<String, String> library(OpenCqrsAdapter adapter) {
        return generate(adapter, "library");
    }

    static Map<String, String> generate(OpenCqrsAdapter adapter, String app) {
        Model model = ModelFactory.create(DocumentLoader.loadDirectory(Path.of("examples/" + app + "/model")));
        Map<String, Object> options = new LinkedHashMap<>();
        Path wiring = Path.of("examples/" + app + "/external-systems");
        if (wiring.toFile().isDirectory()) {
            options.put("wiring", Wiring.load(wiring));
        }
        return adapter.generate(model, options).files();
    }

    /** The runtime of one store target, plus extra sources (drivers) by class name. */
    static InMemoryJava compile(boolean postgres, Map<String, String> extra) {
        return compile(postgres, extra, Map.of());
    }

    static InMemoryJava compile(boolean postgres, Map<String, String> extra, Map<String, String> resources) {
        return InMemoryJava.compile(sources(postgres, extra), resources);
    }

    /** The runtime sources of one store target with the stand-ins it compiles against, plus extra sources. */
    static Map<String, String> sources(boolean postgres, Map<String, String> extra) {
        Map<String, String> sources = new LinkedHashMap<>();
        sources.put("t.support.Failure", Runtime.failure("t", library(new OpenCqrsAdapter())));
        for (String name : new String[] {"Registry", "Cursor", "Subscription", "Write", "Reaction", "Errors", "Ops", "Roles", "External",
                "Worker", "Telemetry"}) {
            sources.put("t.support." + name, Runtime.source(name, "t"));
        }
        String store = postgres ? "Postgres" : "EventSourcingDb";
        sources.put("t.support.Store", Runtime.source("Store" + store, "t"));
        sources.put("t.support.BoundaryGuard", Runtime.source("BoundaryGuard" + store, "t"));
        if (postgres) {
            sources.put("t.store.PostgresEventStoreClient", PostgresBootstrap.storeClient("t"));
        }
        // Without the app's model: the registry lists every stored row (an app passes its declared ids).
        sources.put("t.support.SubscriptionIds", "package t.support; public final class SubscriptionIds {"
                + " public static final java.util.List<String> ALL = null; }");
        sources.put("t.support.MalformedSubject", Bootstrap.malformedSubject("t"));
        sources.put("t.support.DomainRuleException", Bootstrap.domainRuleException("t"));
        sources.put("t.support.IllegalTransitionException", Bootstrap.illegalTransition("t"));
        sources.put("t.support.GuardViolationException", Bootstrap.guardViolation("t"));
        sources.put("org.slf4j.Logger", SLF4J_LOGGER);
        sources.put("org.slf4j.LoggerFactory", SLF4J_FACTORY);
        sources.put("com.opencqrs.esdb.client.ClientException", CLIENT_EXCEPTION);
        sources.put("com.opencqrs.esdb.client.eventql.EventQuery", EVENT_QUERY);
        sources.put("com.opencqrs.esdb.client.Precondition", PRECONDITION);
        sources.put("com.opencqrs.esdb.client.EventCandidate", EVENT_CANDIDATE);
        sources.put("com.opencqrs.esdb.client.EventStoreClient", EVENT_STORE_CLIENT);
        sources.put("com.opencqrs.esdb.client.Event", EVENT);
        sources.put("com.opencqrs.esdb.client.Option", OPTION);
        sources.put("com.opencqrs.framework.client.ConcurrencyException", CONCURRENCY);
        sources.put("com.opencqrs.framework.command.Command", COMMAND);
        sources.put("com.opencqrs.framework.command.CommandSubjectAlreadyExistsException", ALREADY_EXISTS);
        sources.putAll(extra);
        return sources;
    }
}
