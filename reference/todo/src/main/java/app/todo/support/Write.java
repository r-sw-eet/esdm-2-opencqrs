package app.todo.support;

import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The write side's decide-then-append loop. The command router reads the subject, decides and appends on
 * the version it read; a lost race reads again and decides again, at most {@value #MUTATE_ATTEMPTS} times.
 */
public final class Write {

    public static final int MUTATE_ATTEMPTS = 3;

    private Write() {}

    /** Thrown once a command lost every attempt to a concurrent writer; a client retries it. */
    public static final class ConcurrencyConflictException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final String command;
        private final String boundary;

        public ConcurrencyConflictException(String command, String boundary, Throwable last) {
            super(command + " lost " + MUTATE_ATTEMPTS + " concurrent writes" + (boundary == null ? "" : " on " + boundary), last);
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

    /** A caller-assigned identity of a create that no store could address later. */
    public static final class InvalidIdException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public InvalidIdException() {
            super("The id may only hold letters, digits, _ and -");
        }
    }

    // The subject segment alphabet EventSourcingDB accepts, the same on every target.
    private static final java.util.regex.Pattern SAFE_ID = java.util.regex.Pattern.compile("[A-Za-z0-9_-]+");

    /** Refuses a missing or unaddressable caller-assigned id before anything reaches the store. */
    public static void assertSafeId(Object id) {
        if (!(id instanceof String text) || !SAFE_ID.matcher(text).matches()) {
            throw new InvalidIdException();
        }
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

    /** The stored data of every event of one subject, as the event store client of the target reads them. */
    public interface SubjectEvents {
        void read(String subject, Consumer<Map<String, ?>> data);
    }

    /**
     * True when an event of the subject already carries this causation: the command took effect before (a
     * replay after a crash, or a write that committed while its answer was lost), so it is not sent again.
     */
    public static boolean replayed(SubjectEvents events, String subject, String causation) {
        boolean[] found = {false};
        events.read(subject, data -> {
            if (data != null && data.get(META) instanceof Map<?, ?> meta && causation.equals(meta.get(CAUSATION))) {
                found[0] = true;
            }
        });
        return found[0];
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

    /** The identity a reaction mints for the aggregate it creates. */
    public static String mintedId(String causation) {
        return Reaction.mintedId(causation);
    }

    /** Sends a command that creates its subject; the store's pristine precondition makes a lost race final. */
    public static <T> T create(String command, Supplier<T> dispatch) {
        return mutateChecked(command, null, dispatch);
    }

    /** Sends one command; the dispatch must build nothing new per attempt but the decision itself. */
    public static <T> T mutate(String command, Supplier<T> dispatch) {
        return mutateChecked(command, null, dispatch);
    }

    /** The same loop for a boundary write (0007): its last loss names the boundary. */
    public static <T> T mutateChecked(String command, String boundary, Supplier<T> dispatch) {
        for (int attempt = 1; ; attempt++) {
            try {
                return dispatch.get();
            } catch (RuntimeException failure) {
                if (!lostRace(failure)) {
                    throw failure;
                }
                if (attempt >= MUTATE_ATTEMPTS) {
                    throw new ConcurrencyConflictException(command, boundary, failure);
                }
                backoff(attempt);
            }
        }
    }

    // Jittered, so racing writers do not collide again in lockstep.
    static void backoff(int attempt) {
        try {
            Thread.sleep(attempt * 5L + ThreadLocalRandom.current().nextInt(10));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while retrying a lost race", e);
        }
    }
}
