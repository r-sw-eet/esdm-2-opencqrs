package app.todo.support;

/** One image, two roles: {@code api} serves HTTP, {@code worker} runs every subscription; {@code all} both, for local debugging. */
public final class Roles {

    public static final String API = "api";
    public static final String WORKER = "worker";
    public static final String ALL = "all";

    /** The file the worker touches while its feeds run; {@code ops status --alive} reads its age. */
    public static final String HEARTBEAT = System.getenv().getOrDefault("OPS_HEARTBEAT", "/tmp/esdm-worker.alive");

    private Roles() {}

    /** EX_USAGE: the process was started without a role it knows. */
    public static final int EXIT_USAGE = 64;

    /** The role from APP_ROLE; an unset or unknown one is refused, never a silent {@code all}. */
    public static String current() {
        return parse(System.getenv("APP_ROLE"));
    }

    public static String parse(String value) {
        if (!API.equals(value) && !WORKER.equals(value) && !ALL.equals(value)) {
            throw new Invalid(value);
        }
        return value;
    }

    /** Reads the role before anything else runs; an unset or unknown one ends the process with {@value #EXIT_USAGE}. */
    public static String atBoot() {
        try {
            return current();
        } catch (Invalid invalid) {
            System.err.println(invalid.getMessage());
            System.exit(EXIT_USAGE);
            throw invalid;
        }
    }

    public static final class Invalid extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        Invalid(String value) {
            super("APP_ROLE must be one of " + API + ", " + WORKER + ", " + ALL + ", got \"" + (value == null ? "" : value) + "\"");
        }
    }

    public static boolean serves() {
        return !current().equals(WORKER);
    }

    public static boolean works() {
        return !current().equals(API);
    }
}
