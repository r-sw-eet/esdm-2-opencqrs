package app.todo.support;

/** Raised when the aggregate state machine (0001) does not admit a command in the current state. */
public class IllegalTransitionException extends DomainRuleException {
    private static final long serialVersionUID = 1L;

    public IllegalTransitionException(String command, String state) {
        super(command, command + " is not allowed while \"" + state + "\"");
    }
}
