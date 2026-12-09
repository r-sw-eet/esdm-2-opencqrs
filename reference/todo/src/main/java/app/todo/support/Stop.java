package app.todo.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * The end of the process. On a signal the app finishes what it has, closes its stores and exits 0; a silent store does
 * not hold it up, and neither does a boot that still waits for one.
 */
public final class Stop {

    /** Longer than every phase of the stop, shorter than the grace period of the compose file. */
    private static final long LATEST_MS = 12_000;
    private static final Logger log = LoggerFactory.getLogger(Stop.class);
    private static volatile boolean ending;

    private static volatile boolean stopping;

    private volatile ConfigurableApplicationContext context;

    private Stop() {}

    public static Stop onSignal() {
        Stop stop = new Stop();
        Runtime.getRuntime().addShutdownHook(new Thread(stop::signalled, "stop"));
        return stop;
    }

    /** The app runs; before that a signal ends the process at once, as every step of the boot can be repeated. */
    public void serves(ConfigurableApplicationContext running) {
        context = running;
    }

    /** Ends the process for a reason of its own, with a code that says so. */
    public static void exit(int code) {
        ending = true;
        System.exit(code);
    }

    /** A request that has not begun by now might not end in time: its caller asks another instance, or again. */
    public static boolean underWay() {
        return stopping;
    }

    private void signalled() {
        if (ending) {
            Telemetry.stop();
            return;
        }
        stopping = true;
        ConfigurableApplicationContext running = context;
        if (running != null) {
            Thread closing = Thread.ofPlatform().name("stop-context").daemon(true).start(running::close);
            try {
                closing.join(LATEST_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (closing.isAlive()) {
                log.warn("the stores did not close in time, the process ends without them");
            }
        }
        Telemetry.stop();
        // The JVM itself would report the signal as a failure, 143.
        Runtime.getRuntime().halt(0);
    }
}
