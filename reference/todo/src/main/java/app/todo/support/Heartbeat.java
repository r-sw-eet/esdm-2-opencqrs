package app.todo.support;

import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What shows that a worker lives: a file for the healthcheck of its container, and a time in the read store for
 * everyone who asks /health. A watch beside them ends a process whose threads get no turn any more.
 */
public final class Heartbeat {

    /** How often the worker marks itself alive in its container. */
    public static final long HEARTBEAT_EVERY_MS = 5_000;
    /** How often it does so in the read store, by the clock of that store. */
    public static final long WORKER_BEAT_EVERY_MS = 10_000;
    /** Nothing heard for this long: the worker counts as gone. */
    public static final long WORKER_BEAT_STALE_MS = 60_000;

    public static final String BEATS = "heartbeats";
    private static final String WORKER = "worker";
    private static final long WATCH_EVERY_MS = 1_000;
    private static final long STARTED = System.currentTimeMillis();
    private static final Logger log = LoggerFactory.getLogger(Heartbeat.class);

    private interface Turn {
        void take() throws InterruptedException;
    }

    private final MongoDatabase database;
    private final List<Thread> threads = new ArrayList<>();
    private final ReentrantLock turning = new ReentrantLock();
    private volatile boolean beating;
    private volatile long answered;

    public Heartbeat(MongoDatabase database) {
        this.database = database;
    }

    public void start() {
        turning.lock();
        try {
            if (beating) {
                return;
            }
            beating = true;
            every("worker-heartbeat", HEARTBEAT_EVERY_MS, Heartbeat::touch);
            every("worker-beat", WORKER_BEAT_EVERY_MS, this::note);
            long[] turn = {0};
            every("worker-watch", WATCH_EVERY_MS, () -> watch(++turn[0]));
        } finally {
            turning.unlock();
        }
    }

    public void stop() {
        turning.lock();
        try {
            beating = false;
            threads.forEach(Thread::interrupt);
            for (Thread thread : threads) {
                thread.join(HEARTBEAT_EVERY_MS);
            }
            threads.clear();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            turning.unlock();
        }
    }

    private void every(String name, long millis, Turn turn) {
        threads.add(Thread.ofPlatform().name(name).daemon(true).start(() -> {
            try {
                while (beating) {
                    turn.take();
                    Thread.sleep(millis);
                }
            } catch (InterruptedException stopped) {
                // shutting down
            }
        }));
    }

    private static void touch() {
        Path file = Path.of(Roles.HEARTBEAT);
        try {
            if (!Files.exists(file)) {
                Files.createFile(file);
            }
            Files.setLastModifiedTime(file, FileTime.from(Instant.now()));
        } catch (IOException e) {
            log.warn("worker could not mark itself alive: {}", e.toString());
        }
    }

    /** A beat of an earlier run must not vouch for this one. */
    public static void clear() {
        try {
            Files.deleteIfExists(Path.of(Roles.HEARTBEAT));
        } catch (IOException e) {
            log.warn("worker could not clear its heartbeat: {}", e.toString());
        }
    }

    private void note() {
        try {
            database.getCollection(BEATS).updateOne(Filters.eq("_id", WORKER), Updates.currentDate("at"), new UpdateOptions().upsert(true));
        } catch (RuntimeException failure) {
            log.warn("worker could not note its heartbeat, the next one follows: {}", Failure.describe(failure));
        }
    }

    // Lanes and feeds run on virtual threads. The watch counts its own turns, so a paused process is not ended for the pause.
    private void watch(long turn) {
        Thread.startVirtualThread(() -> answered = Math.max(answered, turn));
        if ((turn - answered) * WATCH_EVERY_MS > Ops.HEARTBEAT_STALE_MS) {
            log.error("CRITICAL: The worker stood still for {} s: no virtual thread got a turn. The process ends", Ops.HEARTBEAT_STALE_MS / 1_000);
            // A shutdown hook would need the threads that stand still.
            Runtime.getRuntime().halt(1);
        }
    }

    /** The worker as an entry of {@code degraded}, or null while it was heard of in time. */
    public static Registry.Degraded silent(MongoDatabase database) {
        Document beat = database.getCollection(BEATS).aggregate(List.of(new Document("$match", new Document("_id", WORKER)),
                new Document("$project", new Document("at", 1).append("age", new Document("$subtract", List.of("$$NOW", "$at")))))).first();
        // Nobody was heard of yet: the worker has the time that this process is up.
        long age = beat == null ? System.currentTimeMillis() - STARTED : beat.get("age", Number.class).longValue();
        Instant at = beat == null ? Instant.ofEpochMilli(STARTED) : beat.get("at", Date.class).toInstant();
        return age <= WORKER_BEAT_STALE_MS ? null
                : new Registry.Degraded(WORKER, Times.text(at), "no heartbeat for " + WORKER_BEAT_STALE_MS / 1_000 + " s");
    }
}
