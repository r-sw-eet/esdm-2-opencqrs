package app.todo.support;

import com.opencqrs.framework.command.Command;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The write side's decide-then-append loop. The command router reads the subject, decides and appends on
 * the version it read; a lost race reads again and decides again, as often as the limits below say.
 */
public final class Write {

    public static final int MUTATE_ATTEMPTS = 3;

    /** How often a write that lost a race on a boundary is decided; the losers of a busy one get their turn. */
    public static final int BOUNDARY_ATTEMPTS = 16;
    public static final long BOUNDARY_PAUSE_MS = 25;
    public static final long BOUNDARY_MAX_PAUSE_MS = 1_000;

    /** Below what every store takes in a subject and an index. */
    public static final int MAX_ID_LENGTH = 200;

    private Write() {}

    /** Thrown once a command lost every attempt to a concurrent writer; a client retries it. */
    public static final class ConcurrencyConflictException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String command;
        private final String boundary;

        public ConcurrencyConflictException(String command, String boundary, int lost, Throwable last) {
            super(command + " lost " + lost + " concurrent writes" + (boundary == null ? "" : " on " + boundary), last);
            this.command = command;
            this.boundary = boundary;
        }

        public String command() {
            return command;
        }

        /** The 0007 boundary the write is checked by, null for a plain mutate. */
        public String boundary() {
            return boundary;
        }
    }

    /** The value of a boundary key that the query of the store cannot take. */
    public static final class UnsafeKeyException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public UnsafeKeyException() {
            super("A boundary key is a text, a number or a boolean");
        }
    }

    /** A caller-assigned identity of a create that no store could address later. */
    public static final class InvalidIdException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public InvalidIdException() {
            this("The id may only hold ASCII letters, digits, underscore and hyphen");
        }

        InvalidIdException(String message) {
            super(message);
        }
    }

    // The subject segment alphabet EventSourcingDB accepts, the same on every target.
    private static final java.util.regex.Pattern SAFE_ID = java.util.regex.Pattern.compile("[A-Za-z0-9_-]+");

    /** The id of a create as its caller gave it, refused before anything reaches the store. */
    public static String assertSafeId(Object id) {
        if (id instanceof String text && SAFE_ID.matcher(text).matches()) {
            return text;
        }
        throw new InvalidIdException();
    }

    /** The data of a command that comes from outside, over HTTP or a webhook; a reaction sends what is stored already. */
    public record Outside(Object data) {}

    /** The same for a create whose data may come from outside; a reaction passes on ids from before the limit. */
    public static String assertSafeId(Object id, Object data) {
        String safe = assertSafeId(id);
        if (data instanceof Outside && safe.length() > MAX_ID_LENGTH) {
            throw Errors.invalidId(MAX_ID_LENGTH);
        }
        return safe;
    }

    /** The id a mutate reads by: no subject has events under any other value, so that is "" and never reaches the store. */
    public static String subjectId(Object id) {
        return id instanceof String text && SAFE_ID.matcher(text).matches() ? text : "";
    }

    /** The store refused the append because the subject moved after it was read; never a schema refusal. */
    public static boolean lostRace(Throwable failure) {
        return Store.lostRace(failure);
    }

    // ---- reactions: a command a policy or process manager sends takes effect once -------------

    /** Where a stored event keeps its metadata, in the envelope every generator of the family writes. */
    public static final String META = "nimbusMeta";

    /** The metadata key naming the reaction that sent the command: copied from the command onto its events. */
    public static final String CAUSATION = "causation";

    /** The metadata key of the correlation id. */
    public static final String CORRELATION = "correlationid";

    /** The stored data of every event of one subject, as the event store client of the target reads them. */
    public interface SubjectEvents {
        void read(String subject, Consumer<Map<String, ?>> data);
    }

    /**
     * True when an event of the subject already carries this causation: the command took effect before (a
     * replay after a crash, or a write that committed while its answer was lost), so it is not sent again.
     */
    public static boolean replayed(SubjectEvents events, String subject, Map<String, ?> command) {
        Object causation = command.get(CAUSATION);
        boolean[] found = {false};
        if (causation != null) {
            events.read(subject, data -> {
                if (data != null && data.get(META) instanceof Map<?, ?> meta && causation.equals(meta.get(CAUSATION))) {
                    found[0] = true;
                }
            });
        }
        return found[0];
    }

    /** The metadata of a command a person or a webhook sent: its events keep the correlation id of the request. */
    public static Map<String, Object> requested() {
        String correlation = Telemetry.correlationId();
        return Map.of(CORRELATION, correlation == null ? Ulid.next() : correlation);
    }

    /** The same for a webhook that may come twice: its causation lets the event store know the repeat. */
    public static Map<String, Object> requested(String causation) {
        return Map.of(CORRELATION, requested().get(CORRELATION), CAUSATION, causation);
    }

    /** The metadata of a command a reaction sends: its causation is its correlation id too. */
    public static Map<String, Object> caused(String causation) {
        return Map.of(CORRELATION, causation, CAUSATION, causation);
    }

    /** The identity of a create nothing caused: a UUIDv7, so ids minted later sort later. */
    public static String newId() {
        byte[] bytes = new byte[16];
        ThreadLocalRandom.current().nextBytes(bytes);
        long millis = System.currentTimeMillis();
        for (int i = 5; i >= 0; i--) {
            bytes[i] = (byte) millis;
            millis >>>= 8;
        }
        bytes[6] = (byte) ((bytes[6] & 0x0f) | 0x70);
        bytes[8] = (byte) ((bytes[8] & 0x3f) | 0x80);
        java.nio.ByteBuffer buffer = java.nio.ByteBuffer.wrap(bytes);
        return new java.util.UUID(buffer.getLong(), buffer.getLong()).toString();
    }

    /** The identity of a create that names none: fixed by its causation, so a repeated reaction creates the same one. */
    public static String mintedId(Map<String, ?> command) {
        return command.get(CAUSATION) instanceof String causation ? Reaction.mintedId(causation) : newId();
    }

    /** Sends a command that creates its subject; only its own earlier effect is an answer, any other event there a refusal. */
    public static <T> T create(SubjectEvents events, Command command, Map<String, ?> meta, T id, Supplier<T> dispatch) {
        try {
            return dispatch.get();
        } catch (RuntimeException failure) {
            if (replayed(events, command.getSubject(), meta)) {
                return id;
            }
            throw lostRace(failure) ? Errors.subjectNotPristine(command) : failure;
        }
    }

    /** A create whose aggregate has invariants: the repeat of a reaction is known before they judge it. */
    public static <T> T createJudged(SubjectEvents events, Command command, Map<String, ?> meta, T id, Supplier<T> dispatch) {
        return replayed(events, command.getSubject(), meta) ? id : create(events, command, meta, id, dispatch);
    }

    /** A rule about the state of an aggregate (proposal 0002). */
    public record Invariant<S>(String name, java.util.function.Predicate<S> rule) {}

    /** Refuses a write whose state breaks an invariant; an allowed one only counts when it held in the state before. */
    public static <S> void judge(String command, java.util.List<Invariant<S>> invariants, S before, S after, java.util.List<String> allowed) {
        for (Invariant<S> invariant : invariants) {
            if (!invariant.rule().test(after) && !(allowed.contains(invariant.name()) && !invariant.rule().test(before))) {
                throw Errors.invariantViolation(command, invariant.name(), null);
            }
        }
    }

    private static final ThreadLocal<String> TOUCHED = new ThreadLocal<>();

    /** Told by the check of the boundaries: the last one the write touches, null for none. */
    static void touches(String boundary) {
        TOUCHED.set(boundary);
    }

    /** Sends one command; the dispatch must build nothing new per attempt but the decision itself. */
    public static <T> T mutate(String name, SubjectEvents events, Command command, Map<String, ?> meta, T id, Supplier<T> dispatch) {
        return mutateChecked(name, events, command, meta, id, dispatch);
    }

    /** The same for a command boundaries may judge (0007): a race lost on one gets more attempts, and the last names it. */
    public static <T> T mutateChecked(String name, SubjectEvents events, Command command, Map<String, ?> meta, T id, Supplier<T> dispatch) {
        long end = System.nanoTime() + Store.WRITE_DEADLINE_MS * 1_000_000;
        for (int attempt = 1; ; attempt++) {
            TOUCHED.remove();
            if (replayed(events, command.getSubject(), meta)) {
                return id;
            }
            try {
                return dispatch.get();
            } catch (RuntimeException failure) {
                if (!lostRace(failure)) {
                    // the same command at the same time may have taken effect after the look above, and refuse this one
                    if (replayed(events, command.getSubject(), meta)) {
                        return id;
                    }
                    throw failure;
                }
                String boundary = TOUCHED.get();
                if (attempt >= (boundary == null ? MUTATE_ATTEMPTS : BOUNDARY_ATTEMPTS) || boundary != null && System.nanoTime() > end) {
                    throw new ConcurrencyConflictException(name, boundary, attempt, failure);
                }
                if (boundary == null) {
                    backoff(attempt);
                } else {
                    spread(attempt);
                }
            } finally {
                TOUCHED.remove();
            }
        }
    }

    // Jittered, so racing writers do not collide again in lockstep.
    static void backoff(int attempt) {
        pause(attempt * 5L + ThreadLocalRandom.current().nextInt(10));
    }

    // A random part of a window that doubles with every attempt, so many writers of one instance spread out.
    private static void spread(int attempt) {
        pause(ThreadLocalRandom.current().nextLong(Math.min(BOUNDARY_MAX_PAUSE_MS, BOUNDARY_PAUSE_MS << (attempt - 1)) + 1));
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while retrying a lost race", e);
        }
    }
}
