package app.todo.support;

import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The one failure rule every subscription follows (projections, policies, process manager feeds, outbound
 * handlers): a transient failure is retried until it passes and never counts; any other one counts, and the
 * third halts that subscription on the event, its cursor before it. Nothing after it is skipped.
 */
public final class Failure {

    /** How a failure is treated: retried for ever, final without a halt, or counted towards the halt. */
    public enum Kind {
        TRANSIENT,
        REFUSAL,
        FATAL
    }

    /** The text of a thrown value that cannot be read (its text, its kind or its cause throws): counted as fatal. */
    public static final String UNREADABLE_ERROR = "unreadable error";

    /** Failures that are not transient before the subscription halts. */
    public static final int DETERMINISTIC_ATTEMPTS = 3;

    public static final long INITIAL_DELAY_MS = 500;
    public static final long MAX_DELAY_MS = 30_000;

    private static final Logger log = LoggerFactory.getLogger(Failure.class);

    // A lost race or a store that is briefly out of reach, found by class name so every store target shares it.
    private static final Pattern TRANSIENT = Pattern.compile(
            "Concurrency(Conflict)?Exception|TransportException|ConnectException|NoRouteToHostException"
                    + "|UnknownHostException|SocketException|SocketTimeoutException|HttpConnectTimeoutException"
                    + "|HttpTimeoutException|ClosedChannelException|EOFException|HttpServerException"
                    + "|Mongo(Socket\\w*|Timeout|NotPrimary|NodeIsRecovering|ServerUnavailable|ConnectionPoolCleared)Exception"
                    + "|DataAccessResourceFailureException|CannotGetJdbcConnectionException|SQLTransientConnectionException");

    // The types the HTTP error mapping answers 4xx for, by name: a reaction is refused by what refuses a caller.
    private static final Set<String> REFUSALS = Set.of("CommandSubjectAlreadyExistsException", "ConcurrencyConflictException", "ConcurrencyException", "GuardViolationException", "IllegalTransitionException", "InvalidIdException", "InvalidInput", "Mismatch");

    /** A failure that knows its own kind, such as an outbound call that did or did not reach its system. */
    public interface SelfClassified {
        Kind kind();
    }

    /** How a subscription waits between attempts; a test replaces it. */
    public interface Pause {
        void sleep(long millis) throws InterruptedException;
    }

    public static volatile Pause pause = Thread::sleep;

    /** Raised to leave a subscription on shutdown or on a halt; its cursor stays before the event. */
    public static final class Stopped extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public Stopped(String message) {
            super(message);
        }
    }

    private Failure() {}

    /** The store's own answer decides first, then the cause chain's types; anything unknown counts. */
    public static Kind classify(Throwable failure) {
        if (unreadable(failure)) {
            return Kind.FATAL;
        }
        Kind said = Store.classify(failure);
        if (said != null) {
            return said;
        }
        for (Throwable cause = failure; cause != null; cause = next(cause)) {
            if (cause instanceof SelfClassified known) {
                return known.kind();
            }
        }
        for (Throwable cause = failure; cause != null; cause = next(cause)) {
            if (TRANSIENT.matcher(cause.getClass().getSimpleName()).matches()) {
                return Kind.TRANSIENT;
            }
        }
        for (Throwable cause = failure; cause != null; cause = next(cause)) {
            for (Class<?> type = cause.getClass(); type != null; type = type.getSuperclass()) {
                if (REFUSALS.contains(type.getSimpleName())) {
                    return Kind.REFUSAL;
                }
            }
        }
        return MalformedSubject.refused(failure) ? Kind.REFUSAL : Kind.FATAL;
    }

    /** A configuration error (credentials, a missing database or table, an unknown host at boot): never transient. */
    public static boolean misconfigured(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = next(cause)) {
            if (cause instanceof Worker.Misconfigured) {
                return true;
            }
        }
        return Store.misconfigured(failure) || unresolvedHost(failure) || readStoreRefused(failure);
    }

    // The rules of the domain refused the command: illegal transition, guard, boundary invariant.
    private static final Set<String> DOMAIN_REFUSALS =
            Set.of("DomainRuleException", "IllegalTransitionException", "GuardViolationException", "BoundaryViolationException");

    /**
     * A reaction's command the domain refused: final after one send. A refusal of the command itself (its id,
     * its payload, the store's schema) is not one; it counts towards the halt like any failure.
     */
    public static boolean domainRefusal(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = next(cause)) {
            for (Class<?> type = cause.getClass(); type != null; type = type.getSuperclass()) {
                if (DOMAIN_REFUSALS.contains(type.getSimpleName())) {
                    return true;
                }
            }
        }
        // No aggregate lives under a subject the store refuses: the same answer as an unknown id, as over HTTP.
        return MalformedSubject.refused(failure);
    }

    // Index options that clash with an existing index, bad credentials, a missing grant: no retry gets past them.
    private static final Set<Integer> READ_STORE_REFUSALS = Set.of(13, 18, 68, 85, 86);

    /** The read store refused this app's setup: credentials, a grant, or an index it cannot create. */
    public static boolean readStoreRefused(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = next(cause)) {
            if (cause instanceof com.mongodb.MongoSecurityException) {
                return true;
            }
            if (cause instanceof com.mongodb.MongoServerException server && READ_STORE_REFUSALS.contains(server.getCode())) {
                return true;
            }
        }
        return false;
    }

    /**
     * A store host that does not resolve, however the driver wraps it: at boot "not found" and "temporary
     * failure" (EAI_AGAIN inside a compose network) both mean a wrong name. Some drivers keep only the text.
     */
    public static boolean unresolvedHost(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = next(cause)) {
            if (cause instanceof java.net.UnknownHostException || cause instanceof java.nio.channels.UnresolvedAddressException) {
                return true;
            }
            String text = String.valueOf(cause.getMessage());
            if (text.contains("UnknownHostException") || text.contains("Temporary failure in name resolution")
                    || text.contains("Name or service not known")) {
                return true;
            }
        }
        return false;
    }

    /** The pause before attempt {@code attempt + 1}: 500 ms doubling, capped at 30 s. */
    public static long delay(int attempt) {
        return Math.min(MAX_DELAY_MS, INITIAL_DELAY_MS << Math.min(Math.max(attempt, 1) - 1, 16));
    }

    static Throwable next(Throwable cause) {
        try {
            Throwable deeper = cause.getCause();
            return deeper == cause ? null : deeper;
        } catch (Throwable unreadable) {
            return null;
        }
    }

    /** A thrown value whose text, kind or cause throws when read; reading it again must not escape the count. */
    public static boolean unreadable(Throwable failure) {
        try {
            int depth = 0;
            for (Throwable cause = failure; cause != null && depth++ < 32; ) {
                String.valueOf(cause.getMessage());
                String.valueOf(cause.toString());
                Throwable deeper = cause.getCause();
                cause = deeper == cause ? null : deeper;
            }
            return false;
        } catch (Throwable inspection) {
            return true;
        }
    }

    /** The throwable for a log line, or null when the logger could not read it either. */
    public static Throwable loggable(Throwable failure) {
        return unreadable(failure) ? null : failure;
    }

    /** Throws any throwable unchanged, a checked one too: a stop or a transient failure goes on to the lane as it came. */
    @SuppressWarnings("unchecked")
    public static <E extends Throwable> RuntimeException rethrow(Throwable failure) throws E {
        throw (E) failure;
    }

    /**
     * The failure is, or the thread carries, an interrupt or a stop. Only the caller knows whether that is its own
     * shutdown; anything else is a stray interrupt and transient (a subscription retries the event).
     */
    static boolean interrupted(Throwable failure) {
        return interruptedCause(failure) || Thread.currentThread().isInterrupted();
    }

    /** An interrupt or a stop somewhere in the chain: never counted; the lane decides whether it is the shutdown. */
    public static boolean interruptedCause(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = next(cause)) {
            if (cause instanceof InterruptedException || cause instanceof Stopped
                    || cause.getClass().getSimpleName().equals("ClientInterruptedException")) {
                return true;
            }
        }
        return false;
    }

    /** The failure and, when a deeper cause exists, that cause too: a refused append must not read as a lost race. */
    public static String describe(Throwable failure) {
        if (unreadable(failure)) {
            return UNREADABLE_ERROR;
        }
        Throwable root = failure;
        for (Throwable cause = next(failure); cause != null; cause = next(cause)) {
            root = cause;
        }
        String outer = failure.getClass().getSimpleName() + ": " + failure.getMessage();
        return root == failure ? outer : outer + " <- " + root.getClass().getSimpleName() + ": " + root.getMessage();
    }

    /** The outcome of one event's handling. */
    public enum Outcome {
        DONE,
        HALTED
    }

    /** The value a step produced, or null once the subscription halted on it. */
    public record Result<T>(Outcome outcome, T value) {}

    /** Runs one event's handling under the rule; DONE once it passed, HALTED once the subscription halted on it. */
    public static Outcome handleOrHalt(Registry registry, String id, Registry.EventRef event, Runnable step)
            throws InterruptedException {
        Outcome outcome = run(registry, id, event, () -> {
            step.run();
            return Boolean.TRUE;
        }).outcome();
        if (outcome == Outcome.DONE) {
            done(registry, id, event);
        }
        return outcome;
    }

    /**
     * The same rule for an earlier step that yields a value (decoding an event, finding its lane key). Its
     * success clears nothing: only the event being done does, or a crash loop past this step never halts.
     */
    public static <T> Result<T> valueOrHalt(Registry registry, String id, Registry.EventRef event, Supplier<T> step)
            throws InterruptedException {
        return run(registry, id, event, step);
    }

    /** The event is done: its stored count, if any, is cleared. */
    public static void done(Registry registry, String id, Registry.EventRef event) {
        passed(registry, id, event);
    }

    // Each real failure is counted in the store before the pause, so a restart goes on counting.
    private static <T> Result<T> run(Registry registry, String id, Registry.EventRef event, Supplier<T> step)
            throws InterruptedException {
        int transients = 0;
        while (true) {
            try {
                return new Result<>(Outcome.DONE, step.get());
            } catch (Throwable failure) {
                // Any throwable counts, a sneaky checked one too; an interrupt goes to the caller, who knows if it stops.
                if (interrupted(failure)) {
                    throw failure;
                }
                long delay;
                Integer attempts = classify(failure) == Kind.TRANSIENT ? null : counted(registry, id, event, failure);
                if (attempts == null) {
                    transients++;
                    delay = delay(transients);
                    registry.retrying(id, event, describe(failure));
                    log.warn("subscription {} retries event {} in {} ms (transient): {}", id, event.id(), delay,
                            describe(failure));
                } else if (attempts >= DETERMINISTIC_ATTEMPTS) {
                    registry.halt(id, event, describe(failure), attempts);
                    log.error("CRITICAL: subscription {} halted at event {} ({}) after {} attempts; repair it with"
                            + " ops retry or ops skip", id, event.id(), event.type(), attempts, loggable(failure));
                    return new Result<>(Outcome.HALTED, null);
                } else {
                    delay = delay(attempts);
                    log.warn("subscription {} retries event {} in {} ms (failure {}/{}): {}", id, event.id(), delay,
                            attempts, DETERMINISTIC_ATTEMPTS, describe(failure));
                }
                pause.sleep(delay);
            }
        }
    }

    private static void passed(Registry registry, String id, Registry.EventRef event) {
        try {
            registry.passed(id, event);
        } catch (RuntimeException unavailable) {
            log.warn("subscription {} could not clear the count of event {}: {}", id, event.id(), describe(unavailable));
        }
    }

    // The new count, or null when the failure itself was transient. A real refusal is durable, so
    // its count write waits out a status-store outage instead of being taken for a transient:
    // a refusal that happened must be counted, or the store sees more real attempts than the halt does.
    private static Integer counted(Registry registry, String id, Registry.EventRef event, Throwable failure) {
        int outages = 0;
        while (true) {
            try {
                return registry.failed(id, event, describe(failure));
            } catch (RuntimeException unavailable) {
                if (classify(unavailable) != Kind.TRANSIENT) {
                    throw unavailable;
                }
                outages++;
                try {
                    pause.sleep(delay(outages));
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw unavailable;
                }
            }
        }
    }

    /**
     * A failure of the feed read itself, with no event known: the same rule, counted against the cursor it
     * reads after. Returns the pause before the next read, or -1 once the subscription halted.
     */
    /** A read failure that only says the store was out of reach or ended the stream: shown, never counted. */
    public static boolean outage(Throwable failure) {
        // A read interrupted while the pass goes on was not the shutdown, which never reaches the count.
        return classify(failure) == Kind.TRANSIENT || closedByStore(failure) || interruptedCause(failure);
    }

    public static long readOrHalt(Registry registry, String id, Registry.EventRef cursor, Throwable failure, int transients) {
        if (outage(failure)) {
            registry.retrying(id, cursor, describe(failure));
            long delay = delay(transients);
            log.warn("subscription {} reads again after {} in {} ms (transient): {}", id, cursor.id(), delay, describe(failure));
            return delay;
        }
        Integer attempts = counted(registry, id, cursor, failure);
        if (attempts == null) {
            return delay(transients);
        }
        if (attempts >= DETERMINISTIC_ATTEMPTS) {
            registry.halt(id, cursor, describe(failure), attempts);
            log.error("CRITICAL: subscription {} halted reading after {} after {} attempts; repair it with ops retry",
                    id, cursor.id(), attempts, loggable(failure));
            return -1;
        }
        long delay = delay(attempts);
        log.warn("subscription {} reads again after {} in {} ms (failure {}/{}): {}", id, cursor.id(), delay, attempts,
                DETERMINISTIC_ATTEMPTS, describe(failure));
        return delay;
    }

    // A store that ends the stream (shutting down, restarting, a clean end) is reconnected to, never counted.
    private static boolean closedByStore(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = next(cause)) {
            if (cause instanceof Store.Closed) {
                return true;
            }
        }
        return false;
    }
}
