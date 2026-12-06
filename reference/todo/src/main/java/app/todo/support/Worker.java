package app.todo.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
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
 * Boot and the worker role. Every role probes its stores first and exits on a configuration error, then
 * creates the cursors it lacks; only the worker runs the subscriptions, one thread each.
 */
@Component
public class Worker implements InitializingBean, SmartLifecycle {

    /** How often the worker marks itself alive while its feeds run. */
    public static final long HEARTBEAT_EVERY_MS = 5_000;

    private static final Logger log = LoggerFactory.getLogger(Worker.class);

    private final List<Subscription.Definition> definitions;
    private final Store store;
    private final MongoTemplate mongo;
    private final Registry registry;
    private final Cursor cursor;
    private final List<Thread> threads = new ArrayList<>();
    private volatile boolean running;
    private volatile Thread heartbeat;

    public Worker(List<Subscription.Definition> definitions, Store store, MongoTemplate mongo, Registry registry,
            Cursor cursor, Subscription.Decoder decoder) {
        this.definitions = definitions;
        this.store = store;
        this.mongo = mongo;
        this.registry = registry;
        this.cursor = cursor;
    }

    /** Runs while the context starts, so neither role serves or reads before its stores answered. */
    @Override
    public void afterPropertiesSet() throws InterruptedException {
        if (Roles.works()) {
            clearHeartbeat();
        }
        probeStores();
        Map<String, Subscription.Start> starts = new LinkedHashMap<>();
        for (Subscription.Definition definition : definitions) {
            if (definition.formerId() != null) {
                cursor.carryOver(definition.formerId(), definition.id());
            }
            starts.put(definition.id(), definition.start());
        }
        cursor.ensure(starts, store::head);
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

    // Only a configuration error ends the boot; anything else (a store not up yet, a stray answer) is waited out.
    static void probe(String name, Runnable call) throws InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                call.run();
                return;
            } catch (RuntimeException failure) {
                if (Failure.misconfigured(failure)) {
                    log.error("configuration error: {}: {}", name, Failure.describe(failure));
                    throw new Misconfigured("the " + name + " refuses this app's configuration", failure);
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
        heartbeat = Thread.ofPlatform().name("worker-heartbeat").daemon(true).start(this::beat);
        threads.add(heartbeat);
        for (Subscription.Definition definition : definitions) {
            Subscription subscription = new Subscription(definition, store, registry, cursor);
            Thread thread = Thread.ofPlatform().name(definition.id()).daemon(false).start(() -> {
                while (true) {
                    try {
                        subscription.run();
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

    /** A feed never ends on its own: one that did stops the beat and the process, which the restart policy brings back. */
    private void ended(String id, Throwable failure) {
        Thread beating = heartbeat;
        if (beating != null) {
            beating.interrupt();
            try {
                beating.join(HEARTBEAT_EVERY_MS);
            } catch (InterruptedException stopping) {
                Thread.currentThread().interrupt();
            }
        }
        clearHeartbeat();
        log.error("CRITICAL: The feed of {} ended: {}", id, Failure.describe(failure), Failure.loggable(failure));
        // Exits from a thread of its own: the shutdown hook joins every feed thread, this one included.
        Thread.ofPlatform().name("worker-exit").start(() -> System.exit(1));
    }

    /** A beat of an earlier run must not vouch for this one before its feeds run. */
    public static void clearHeartbeat() {
        try {
            Files.deleteIfExists(Path.of(Roles.HEARTBEAT));
        } catch (IOException e) {
            log.warn("worker could not clear its heartbeat: {}", e.toString());
        }
    }

    private void beat() {
        Path file = Path.of(Roles.HEARTBEAT);
        try {
            while (running) {
                try {
                    if (!Files.exists(file)) {
                        Files.createFile(file);
                    }
                    Files.setLastModifiedTime(file, FileTime.from(Instant.now()));
                } catch (IOException e) {
                    log.warn("worker could not mark itself alive: {}", e.toString());
                }
                Thread.sleep(HEARTBEAT_EVERY_MS);
            }
        } catch (InterruptedException stopped) {
            // shutting down
        }
    }

    @Override
    public void stop() {
        running = false;
        threads.forEach(Thread::interrupt);
        for (Thread thread : threads) {
            try {
                thread.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        threads.clear();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
