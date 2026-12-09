package app.todo.support;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

/**
 * Boot and the worker role. Every role probes its stores first and exits on a configuration error; only the worker
 * upgrades the rows, creates the cursors it lacks and runs the subscriptions, one thread each.
 */
@Component
public class Worker implements InitializingBean, SmartLifecycle {

    /** A boot step that fails this often in a way no waiting gets past ends the process. */
    public static final int BOOT_ATTEMPTS = 3;
    /** The feeds have STOP_DEADLINE_MS of their own; this is what all threads together get. */
    private static final long JOIN_MS = 10_000;

    private static final Logger log = LoggerFactory.getLogger(Worker.class);

    private final List<Subscription.Definition> definitions;
    private final Store store;
    private final MongoTemplate mongo;
    private final Registry registry;
    private final Cursor cursor;
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running;
    private final Heartbeat heartbeat;

    public Worker(List<Subscription.Definition> definitions, Store store, MongoTemplate mongo, Registry registry,
            Cursor cursor, Subscription.Decoder decoder) {
        this.definitions = definitions;
        this.store = store;
        this.mongo = mongo;
        this.registry = registry;
        this.cursor = cursor;
        this.heartbeat = new Heartbeat(mongo.getDb());
    }

    /** Runs while the context starts, so neither role serves or reads before its stores answered. */
    @Override
    public void afterPropertiesSet() throws InterruptedException {
        if (Roles.works()) {
            Heartbeat.clear();
        }
        probeStores();
        // Before the upgrade of rows: a long one must not look like a dead worker.
        if (Roles.works()) {
            heartbeat.start();
        }
        probe("readStore", () -> {
            new Upgrade(mongo.getDb()).ensureIndexes(ReadModels.ALL);
            definitions.forEach(Subscription.Definition::prepare);
        });
        if (Roles.works()) {
            probe("readStore rows", () -> new Upgrade(mongo.getDb()).run(ReadModels.ALL));
            probe("start positions", this::startPositions);
        }
    }

    private void startPositions() {
        Map<String, Subscription.Start> starts = new LinkedHashMap<>();
        for (Subscription.Definition definition : definitions) {
            if (definition.formerId() != null) {
                cursor.carryOver(definition.formerId(), definition.id());
            }
            starts.put(definition.id(), definition.start());
        }
        cursor.ensure(starts, store::head);
        cursor.check(starts.keySet(), store);
    }

    /** A store refused this app's configuration: the process ends with {@value #EXIT_CONFIG}. */
    public static final class Misconfigured extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        public Misconfigured(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** EX_CONFIG: a restart cannot help, an operator has to fix the configuration. */
    public static final int EXIT_CONFIG = 78;

    /** A real, authenticated call to every store; a configuration error ends the process. */
    public void probeStores() throws InterruptedException {
        probe("eventStore", () -> {
            store.prepare();
            store.probe();
        });
        probe("readStore", () -> probeReadStore(mongo));
    }

    /** An authenticated call on the app's database; MongoDB answers a ping without credentials. */
    public static void probeReadStore(MongoTemplate mongo) {
        mongo.getDb().listCollectionNames().first();
    }

    /** Logs a configuration error that an operator has to fix, and gives the exception that ends the process for it. */
    public static Misconfigured misconfigured(String name, String why) {
        log.error("configuration error: {}: {}", name, why);
        return new Misconfigured("the " + name + " has no usable configuration", null);
    }

    // A store that is not up yet is waited out, a refused configuration ends the boot at once, anything else at its third time.
    static void probe(String name, Runnable call) throws InterruptedException {
        int counted = 0;
        for (int attempt = 1; ; attempt++) {
            try {
                call.run();
                return;
            } catch (RuntimeException failure) {
                if (Failure.misconfigured(failure)) {
                    log.error("configuration error: {}: {}", name, Failure.describe(failure));
                    throw new Misconfigured("the " + name + " refuses this app's configuration", failure);
                }
                if (Failure.classify(failure) != Failure.Kind.TRANSIENT && ++counted == BOOT_ATTEMPTS) {
                    log.error("boot failed: {}: {}", name, Failure.describe(failure), Failure.loggable(failure));
                    throw new IllegalStateException("boot failed: " + name, failure);
                }
                long delay = Failure.delay(attempt);
                log.warn("waiting for {} ({}), probing again in {} ms: {}", name, attempt, delay, Failure.describe(failure));
                Thread.sleep(delay);
            }
        }
    }

    @Override
    public void start() {
        running = true;
        if (!Roles.works()) {
            return;
        }
        threads.add(Thread.ofPlatform().name("worker-deletes").daemon(true).start(this::forgetDeletes));
        definitions.forEach(Subscription.Definition::begin);
        for (Subscription.Definition definition : definitions) {
            Subscription subscription = new Subscription(definition, store, registry, cursor);
            Thread thread = Thread.ofPlatform().name(definition.id()).daemon(false).start(() -> {
                while (true) {
                    try {
                        subscription.run();
                        ended(definition.id(), new IllegalStateException("it returned"));
                    } catch (InterruptedException | Failure.Stopped stopped) {
                        if (!running) {
                            return;
                        }
                        // Not the shutdown: a stray interrupt is transient, the feed reads on from its saved cursor.
                        Thread.interrupted();
                        log.warn("subscription {} was interrupted while the worker runs; it reads on: {}", definition.id(),
                                Failure.describe(stopped));
                        try {
                            Failure.pause.sleep(Failure.INITIAL_DELAY_MS);
                        } catch (InterruptedException stopping) {
                            if (!running) {
                                return;
                            }
                        }
                        continue;
                    } catch (RuntimeException | Error failure) {
                        ended(definition.id(), failure);
                    }
                    return;
                }
            });
            threads.add(thread);
        }
        log.info("worker runs {} subscriptions", definitions.size());
    }

    private void forgetDeletes() {
        try {
            while (running) {
                try {
                    Rows.forgetDeletes(mongo.getDb(), ReadModels.ALL, cursor);
                } catch (RuntimeException failure) {
                    log.warn("old deletes were not cleared, the next round tries it again: {}", Failure.describe(failure));
                }
                Thread.sleep(Rows.DELETED_SWEEP_MS);
            }
        } catch (InterruptedException stopped) {
            // shutting down
        }
    }

    /** A feed never ends on its own: one that did stops the beat and the process, which the restart policy brings back. */
    private void ended(String id, Throwable failure) {
        if (!running) {
            return;
        }
        heartbeat.stop();
        Heartbeat.clear();
        log.error("CRITICAL: The feed of {} ended: {}", id, Failure.describe(failure), Failure.loggable(failure));
        // From a thread of its own: an exit waits for hooks, and this thread may be one that a stop waits for.
        Thread.ofPlatform().name("worker-exit").start(() -> Stop.exit(1));
    }

    /** Ends the marks of life, for who uses the beans without running the worker. */
    void silence() {
        heartbeat.stop();
    }

    @Override
    public void stop() {
        running = false;
        threads.forEach(Thread::interrupt);
        definitions.forEach(definition -> threads.add(Thread.ofPlatform().daemon().name(definition.id() + "-stop").start(definition::stop)));
        long deadline = System.nanoTime() + JOIN_MS * 1_000_000;
        try {
            for (Thread thread : threads) {
                thread.join(Math.max(1, (deadline - System.nanoTime()) / 1_000_000));
                if (thread.isAlive()) {
                    log.warn("{} did not end in time, the stores are closed under it", thread.getName());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        heartbeat.stop();
        threads.clear();
    }

    /** In a thread of its own: with both roles in one process the worker and the HTTP side stop at the same time. */
    @Override
    public void stop(Runnable done) {
        Thread.ofPlatform().name("worker-stop").start(() -> {
            try {
                stop();
            } finally {
                done.run();
            }
        });
    }

    /** The phase in which the web server finishes its requests. */
    @Override
    public int getPhase() {
        return DEFAULT_PHASE - 1_024;
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
