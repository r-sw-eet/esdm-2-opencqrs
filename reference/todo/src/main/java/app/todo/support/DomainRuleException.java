package app.todo.support;

/**
 * A command was refused by a domain rule. A model's {@code rejection:} says that a command must be
 * refused, not which rule refuses it, so emitted scenario tests assert this type rather than a subtype.
 */
public abstract class DomainRuleException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String command;

    protected DomainRuleException(String command, String message) {
        super(message);
        this.command = command;
    }

    public String command() {
        return command;
    }
}
