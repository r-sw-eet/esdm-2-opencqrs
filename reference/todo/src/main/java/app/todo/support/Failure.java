package app.todo.support;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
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

    /** How many links of a cause chain are read. */
    private static final int CAUSE_DEPTH = 32;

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

    /**
     * The pauses between the attempts of one feed or engine. Once it is over nothing is tried again: a pause ends at
     * once, while an attempt that runs is never interrupted by it.
     */
    public static final class Attempts {
        private final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        private final Set<Thread> pausing = new java.util.HashSet<>();
        private boolean over;

        public boolean over() {
            lock.lock();
            try {
                return over;
            } finally {
                lock.unlock();
            }
        }

        public void end() {
            lock.lock();
            try {
                over = true;
                pausing.forEach(Thread::interrupt);
            } finally {
                lock.unlock();
            }
        }

        /** Waits before the next attempt, or leaves with {@link Stopped} when there is none. */
        public void pause(long millis) throws InterruptedException {
            lock.lock();
            try {
                if (over) {
                    throw new Stopped("nothing is tried again");
                }
                pausing.add(Thread.currentThread());
            } finally {
                lock.unlock();
            }
            InterruptedException woken = null;
            try {
                pause.sleep(millis);
            } catch (InterruptedException e) {
                woken = e;
            }
            lock.lock();
            try {
                pausing.remove(Thread.currentThread());
                if (over) {
                    // The interrupt was for the pause, and what this thread still has to store must not meet it.
                    Thread.interrupted();
                    throw new Stopped("nothing is tried again");
                }
            } finally {
                lock.unlock();
            }
            if (woken != null) {
                throw woken;
            }
        }
    }

    private Failure() {}

    /** The first link of the cause chain that says what failed decides; anything unknown counts. */
    public static Kind classify(Throwable failure) {
        if (unreadable(failure)) {
            return Kind.FATAL;
        }
        for (Throwable cause : causes(failure)) {
            Kind kind = kindOf(cause);
            if (kind != null) {
                return kind;
            }
        }
        return Kind.FATAL;
    }

    private static Kind kindOf(Throwable cause) {
        if (cause instanceof SelfClassified known) {
            return known.kind();
        }
        Kind store = Store.classify(cause);
        if (store != null) {
            return store;
        }
        if (cause instanceof Write.ConcurrencyConflictException || stop(cause)) {
            return Kind.TRANSIENT;
        }
        // A taken subject stays taken: the create is refused for good.
        if (cause instanceof DomainRuleException || cause instanceof com.opencqrs.framework.command.CommandSubjectAlreadyExistsException) {
            return Kind.REFUSAL;
        }
        if (cause instanceof com.mongodb.MongoException mongo) {
            return readStoreRefused(mongo) || !unreachable(mongo) ? Kind.FATAL : Kind.TRANSIENT;
        }
        if (cause instanceof java.io.IOException) {
            return transportRefused(cause) ? Kind.FATAL : Kind.TRANSIENT;
        }
        return null;
    }

    /** Malformed HTTP, or TLS that refused to start; a peer that closes an established TLS connection is a close. */
    public static boolean transportRefused(Throwable failure) {
        return causes(failure).stream().anyMatch(cause -> cause instanceof java.net.ProtocolException
                || cause instanceof javax.net.ssl.SSLHandshakeException || cause instanceof javax.net.ssl.SSLPeerUnverifiedException
                || cause instanceof javax.net.ssl.SSLProtocolException || cause instanceof javax.net.ssl.SSLKeyException
                || cause instanceof java.security.cert.CertificateException);
    }

    /** A configuration error (credentials, a missing database or table, an unknown host at boot): never transient. */
    public static boolean misconfigured(Throwable failure) {
        return causes(failure).stream().anyMatch(cause -> cause instanceof Worker.Misconfigured || Store.misconfigured(cause)
                || unresolvedHost(cause) || (cause instanceof com.mongodb.MongoException mongo && readStoreRefused(mongo)));
    }

    // Bad credentials, a missing grant, and an index of the same name or keys but another definition.
    private static final Set<Integer> READ_STORE_REFUSALS = Set.of(13, 18, 68, 85, 86);

    private static boolean readStoreRefused(com.mongodb.MongoException failure) {
        return failure instanceof com.mongodb.MongoSecurityException || READ_STORE_REFUSALS.contains(failure.getCode());
    }

    // A server that is going down, not yet up or no primary any more, and the labels the driver retries on.
    private static final Set<Integer> READ_STORE_RETRIES = Set.of(6, 7, 89, 91, 189, 9001, 10107, 11600, 11602, 13435, 13436);
    private static final List<String> RETRY_LABELS = List.of("RetryableWriteError", "TransientTransactionError", "ResetPool");

    private static boolean unreachable(com.mongodb.MongoException failure) {
        return failure instanceof com.mongodb.MongoSocketException || failure instanceof com.mongodb.MongoTimeoutException
                || failure instanceof com.mongodb.MongoNotPrimaryException || failure instanceof com.mongodb.MongoNodeIsRecoveringException
                || failure instanceof com.mongodb.MongoServerUnavailableException || failure instanceof com.mongodb.MongoInterruptedException
                || failure instanceof com.mongodb.MongoConnectionPoolClearedException || READ_STORE_RETRIES.contains(failure.getCode())
                || RETRY_LABELS.stream().anyMatch(failure::hasErrorLabel);
    }

    /**
     * A store host that does not resolve, however the driver wraps it: at boot "not found" and "temporary
     * failure" (EAI_AGAIN inside a compose network) both mean a wrong name. Some drivers keep only the text.
     */
    private static boolean unresolvedHost(Throwable cause) {
        String text = String.valueOf(cause.getMessage());
        return cause instanceof java.net.UnknownHostException || cause instanceof java.nio.channels.UnresolvedAddressException
                || text.contains("UnknownHostException") || text.contains("Temporary failure in name resolution")
                || text.contains("Name or service not known");
    }

    /** The pause before attempt {@code attempt + 1}: 500 ms doubling, capped at 30 s. */
    public static long delay(long attempt) {
        return Math.min(MAX_DELAY_MS, INITIAL_DELAY_MS << Math.min(Math.max(attempt, 1) - 1, 16));
    }

    /** The failure and its causes, outermost first, at most {@value #CAUSE_DEPTH} of them. */
    static List<Throwable> causes(Throwable failure) {
        List<Throwable> chain = new ArrayList<>();
        for (Throwable cause = failure; cause != null && chain.size() < CAUSE_DEPTH; cause = cause.getCause()) {
            chain.add(cause);
        }
        return chain;
    }

    /** A thrown value whose text, kind or cause throws when read; reading it again must not escape the count. */
    public static boolean unreadable(Throwable failure) {
        try {
            for (Throwable cause : causes(failure)) {
                String.valueOf(cause.getMessage());
                String.valueOf(cause.toString());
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

    /** An interrupt or a stop: never counted; the caller knows whether it is its own shutdown. */
    static boolean interrupted(Throwable failure) {
        return Thread.currentThread().isInterrupted() || (!unreadable(failure) && causes(failure).stream().anyMatch(Failure::stop));
    }

    private static boolean stop(Throwable cause) {
        return cause instanceof InterruptedException || cause instanceof Stopped || cause instanceof java.io.InterruptedIOException
                && !(cause instanceof java.net.SocketTimeoutException) || cause instanceof com.mongodb.MongoInterruptedException
                || cause instanceof com.opencqrs.esdb.client.ClientException.InterruptedException;
    }

    /** The whole chain, so a wrapper never hides whether a lost race or a broken command stopped the feed. */
    public static String describe(Throwable failure) {
        if (unreadable(failure)) {
            return UNREADABLE_ERROR;
        }
        return causes(failure).stream()
                .map(cause -> cause.getClass().getSimpleName()
                        + (cause instanceof java.sql.SQLException sql && sql.getSQLState() != null ? " " + sql.getSQLState() : "")
                        + ": " + cause.getMessage())
                .collect(java.util.stream.Collectors.joining("; caused by "));
    }

    /** What a step gave, or how it ended without: {@code HALTED}, or {@code PASSED} by another worker meanwhile. */
    public enum End {
        DONE,
        HALTED,
        PASSED
    }

    /** {@code troubled}: the event failed before, so its status is still to be cleared. */
    public record Outcome<T>(End end, T value, boolean troubled) {}

    /**
     * Runs a step until it passes: a transient failure never counts, any other counts before the pause, the third halts.
     * Only the event being done clears the count, or a crash loop behind this step would never halt.
     */
    public static <T> Outcome<T> valueOrHalt(Registry registry, String id, Registry.EventRef event, Attempts attempts, Supplier<T> step)
            throws InterruptedException {
        int failures = registry.failuresOf(id, event);
        for (int tries = 1; ; tries++) {
            try {
                T value = step.get();
                return new Outcome<>(End.DONE, value, tries > 1 || failures > 0);
            } catch (Throwable failure) {
                // Any throwable counts, a sneaky checked one too; an interrupt goes to the caller, who knows if it stops.
                if (interrupted(failure)) {
                    throw failure;
                }
                long delay = delay(tries);
                if (classify(failure) == Kind.TRANSIENT) {
                    registry.retrying(id, event, describe(failure), failures);
                    log.warn("subscription {} retries event {} in {} ms (transient): {}", id, event.id(), delay, describe(failure));
                } else if (++failures >= DETERMINISTIC_ATTEMPTS) {
                    if (!registry.halt(id, event, describe(failure), failures)) {
                        return new Outcome<>(End.PASSED, null, true);
                    }
                    log.error("CRITICAL: subscription {} halted at event {} ({}) after {} attempts; ops retry {} tries it again,"
                            + " ops skip {} {} passes over it", id, event.id(), event.type(), failures, id, id, event.id(), loggable(failure));
                    return new Outcome<>(End.HALTED, null, true);
                } else {
                    registry.failed(id, event, describe(failure), failures);
                    log.warn("subscription {} retries event {} in {} ms (failure {}/{}): {}", id, event.id(), delay, failures,
                            DETERMINISTIC_ATTEMPTS, describe(failure));
                }
                attempts.pause(delay);
            }
        }
    }

    /** The last step of an event: true once it passed and its status is cleared, false once the subscription halted. */
    public static boolean handleOrHalt(Registry registry, String id, Registry.EventRef event, Attempts attempts, boolean troubled,
            Runnable step) throws InterruptedException {
        Outcome<Boolean> outcome = valueOrHalt(registry, id, event, attempts, () -> {
            step.run();
            return Boolean.TRUE;
        });
        if (outcome.end() == End.HALTED) {
            return false;
        }
        if (troubled || outcome.troubled() || registry.isTroubled(id, event)) {
            registry.passed(id, event);
        }
        return true;
    }

    /** The reference a failed read is shown under: the cursor it reads after. */
    public static Registry.EventRef readAfter(Long cursor) {
        return new Registry.EventRef(cursor == null ? "start" : String.valueOf(cursor), Registry.READ_AFTER);
    }

    /**
     * A failure of the feed read itself, with no event known: the same rule, counted against the cursor it
     * reads after. Returns the pause before the next read, or -1 once the subscription halted.
     */
    public static long readOrHalt(Registry registry, String id, Long cursor, Throwable failure, int tries) {
        Registry.EventRef event = readAfter(cursor);
        long delay = delay(tries);
        int failures = registry.failuresOf(id, event);
        // A read interrupted while the subscription goes on was not the shutdown.
        if (classify(failure) == Kind.TRANSIENT) {
            registry.retrying(id, event, describe(failure), failures);
            log.warn("subscription {} reads again after {} in {} ms (transient): {}", id, event.id(), delay, describe(failure));
            return delay;
        }
        failures++;
        if (failures >= DETERMINISTIC_ATTEMPTS) {
            registry.halt(id, event, describe(failure), failures);
            log.error("CRITICAL: subscription {} halted reading after {} after {} attempts; ops retry {} tries it again",
                    id, event.id(), failures, id, loggable(failure));
            return -1;
        }
        registry.failed(id, event, describe(failure), failures);
        log.warn("subscription {} reads again after {} in {} ms (failure {}/{}): {}", id, event.id(), delay, failures,
                DETERMINISTIC_ATTEMPTS, describe(failure));
        return delay;
    }
}
