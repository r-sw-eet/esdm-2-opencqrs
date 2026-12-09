package app.todo.support;

/** A write that would leave an aggregate (proposal 0002) or a boundary (proposal 0007) with a broken invariant. */
public class InvariantViolationException extends DomainRuleException {
    private static final long serialVersionUID = 1L;

    private final String invariant;
    private final String boundary;

    public InvariantViolationException(String command, String invariant, String boundary) {
        super(command, command + " breaks " + invariant + (boundary == null ? "" : " of " + boundary));
        this.invariant = invariant;
        this.boundary = boundary;
    }

    public String invariant() {
        return invariant;
    }

    /** Null for an invariant of an aggregate. */
    public String boundary() {
        return boundary;
    }
}
