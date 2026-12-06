package app.todo.support;

/** Raised when a FEEL precondition (0002) on an admitted command evaluates false. */
public class GuardViolationException extends DomainRuleException {
    private static final long serialVersionUID = 1L;

    public GuardViolationException(String command, String expression) {
        super(command, command + " requires: " + expression);
    }
}
