package app.todo.support;

/**
 * The family's error constructors and their classification. The HTTP answer of each is the app's
 * {@code ApiExceptionHandler} ({@code toHttp}); a reaction treats as a refusal what that answers 4xx for.
 */
public final class Errors {

    private Errors() {}

    /** A create whose subject already has events; the router raises it for a lost pristine race too. */
    public static RuntimeException subjectNotPristine(com.opencqrs.framework.command.Command command) {
        return new com.opencqrs.framework.command.CommandSubjectAlreadyExistsException(
                "Subject " + command.getSubject() + " already has events", command);
    }

    public static RuntimeException concurrencyConflict(String command, Throwable last) {
        return new Write.ConcurrencyConflictException(command, null, Write.MUTATE_ATTEMPTS, last);
    }

    /** A boundary write that lost every race names its boundary. */
    public static RuntimeException concurrentWrite(String command, String boundary, Throwable last) {
        return new Write.ConcurrencyConflictException(command, boundary, Write.BOUNDARY_ATTEMPTS, last);
    }

    public static RuntimeException illegalTransition(String command, String status) {
        return new IllegalTransitionException(command, status);
    }

    public static RuntimeException guardViolation(String command, String rule) {
        return new GuardViolationException(command, rule);
    }

    /** A write that would leave its aggregate in a state that breaks one of its invariants. */
    public static RuntimeException invariantViolation(String command, String invariant) {
        return invariantViolation(command, invariant, null);
    }

    /** The same for an invariant of a boundary. */
    public static RuntimeException invariantViolation(String command, String invariant, String boundary) {
        return new InvariantViolationException(command, invariant, boundary);
    }

    public static RuntimeException invalidId() {
        return new Write.InvalidIdException();
    }

    /** An id of a caller that is longer than {@code limit} characters. */
    public static RuntimeException invalidId(int limit) {
        return new Write.InvalidIdException("The id may have at most " + limit + " characters");
    }

    /** The event store refused an event of a command for its size. */
    public static RuntimeException eventTooLarge(Throwable cause) {
        return new EventTooLarge(cause);
    }

    public static final class EventTooLarge extends RuntimeException {
        private static final long serialVersionUID = 1L;

        EventTooLarge(Throwable cause) {
            super("An event of this command is larger than the event store accepts", cause);
        }
    }

    public static RuntimeException invalidInput(String message) {
        return new EventSchemas.InvalidInput(message);
    }

    public static boolean isTransient(Throwable failure) {
        return Failure.classify(failure) == Failure.Kind.TRANSIENT;
    }

    public static boolean isRefusal(Throwable failure) {
        return Failure.classify(failure) == Failure.Kind.REFUSAL;
    }

    public static boolean isMisconfigured(Throwable failure) {
        return Failure.misconfigured(failure);
    }
}
