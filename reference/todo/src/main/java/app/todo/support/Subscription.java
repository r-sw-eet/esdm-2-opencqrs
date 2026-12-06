package app.todo.support;

import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One subscription's runner: it reads the store after its cursor, hands each event it has a handler for to
 * the lane of its key (one key in stream order, other keys side by side) and saves the cursor over the
 * gap-free prefix of done events only. A halt stops the feed until a repair; a failed read is retried or
 * counted against the cursor by the same rule as a failed event.
 */
public final class Subscription {

    /** Where a subscription without a cursor starts: the whole history, or what happens from now on. */
    public enum Start {
        BEGINNING,
        END
    }

    /** One stored event as every store hands it out; {@code data} is the envelope {@code { payload, nimbusMeta }}. */
    public record Event(String id, String type, String subject, Instant time, Map<String, ?> data) {

        public long position() {
            return Long.parseLong(id);
        }

        /** The event's metadata: causation and correlation, as the family envelope keeps them. */
        @SuppressWarnings("unchecked")
        public Map<String, ?> meta() {
            return data != null && data.get(Write.META) instanceof Map<?, ?> meta ? (Map<String, ?>) meta : Map.of();
        }
    }

    /** What a subscribing component declares: its id, start, the wire types it takes, its lane key and handler. */
    public interface Definition {
        String id();

        /** The id it ran under before the family names, whose cursor carries over once; null for none. */
        default String formerId() {
            return null;
        }

        Start start();

        /** Wire type to the class its payload decodes to; every other type is passed over. */
        Map<String, Class<?>> types();

        /** The lane key of a decoded event; null means it touches nothing and is done at once. */
        Object key(Object event, Event raw);

        void handle(Object event, Event raw);
    }

    /** Turns an event's payload into the class its type names. */
    public interface Decoder {
        Object decode(Event raw, Class<?> type);
    }

    /** Lanes per subscription: events of one key share a lane, so they apply in stream order. */
    public static final int IN_FLIGHT = 16;

    /** Events held in flight before the feed waits: bounds memory and what a crash hands in again. */
    public static final int WINDOW = 1024;

    /** The cursor is saved at most this often while events pass, and once when the feed stops. */
    public static final long SAVE_EVERY_MS = 100;

    /** How often a halted subscription looks for its repair. */
    public static final long RELEASE_POLL_MS = 1_000;

    private static final Logger log = LoggerFactory.getLogger(Subscription.class);

    public static volatile Decoder decoder;

    private final Definition definition;
    private final Store store;
    private final Registry registry;
    private final Cursor cursor;
    // A read failed and nothing was read since: the first event read clears the count against the cursor.
    private volatile boolean readFailed;
    // One of those failures was counted: only an event read clears it, a reopened feed does not.
    private volatile boolean readCounted;

    public Subscription(Definition definition, Store store, Registry registry, Cursor cursor) {
        this.definition = definition;
        this.store = store;
        this.registry = registry;
        this.cursor = cursor;
    }

    /** Raised inside the feed once a lane halted, to leave the read. */
    private static final class Halt extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Halt() {
            super(null, null, false, false);
        }
    }

    /** Runs until the thread is interrupted. */
    public void run() throws InterruptedException {
        String id = definition.id();
        registry.register(id);
        int readTransients = 0;
        while (true) {
            awaitRepair(id);
            Long after;
            String skip;
            try {
                after = cursor.load(id);
                skip = registry.skipping(id);
            } catch (RuntimeException unavailable) {
                readTransients++;
                if (Failure.readOrHalt(registry, id, readRef(null), unavailable, readTransients) < 0) {
                    continue;
                }
                Failure.pause.sleep(Failure.delay(readTransients));
                continue;
            }
            Pass pass = new Pass(after, skip);
            Throwable failure = pass.read();
            if (pass.halted.get()) {
                continue;
            }
            if (pass.progressed) {
                readTransients = 0;
            }
            readTransients++;
            long delay = Failure.readOrHalt(registry, id, readRef(pass.window.savable()), failure, readTransients);
            readFailed = true;
            readCounted |= !Failure.outage(failure);
            if (delay >= 0) {
                Failure.pause.sleep(delay);
            }
        }
    }

    private static Registry.EventRef readRef(Long position) {
        return new Registry.EventRef(position == null ? "-1" : String.valueOf(position), Registry.READ_AFTER);
    }

    // A halt stays until ops retry or ops skip clears it; a restart does not.
    private void awaitRepair(String id) throws InterruptedException {
        while (true) {
            try {
                if (!registry.isHalted(id)) {
                    return;
                }
            } catch (RuntimeException unavailable) {
                // the status store is out of reach: look again
            }
            Failure.pause.sleep(RELEASE_POLL_MS);
        }
    }

    /** One read of the store after the cursor, with its lanes and window, until it fails, ends or halts. */
    private final class Pass {

        private final String id = definition.id();
        private final Window window;
        private final Lanes lanes;
        private final AtomicBoolean halted = new AtomicBoolean();
        // The oldest event a lane halted on: entries after it wait for the repair, older ones of other lanes still run.
        private final java.util.concurrent.atomic.AtomicLong haltedAt = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
        private final AtomicReference<Store.Feed> feed = new AtomicReference<>();
        private String skip;
        private boolean progressed;

        Pass(Long after, String skip) {
            this.window = new Window(after);
            this.lanes = new Lanes(id);
            this.skip = skip;
        }

        // Returns what ended the read; the lanes are through and the cursor saved when it returns.
        Throwable read() throws InterruptedException {
            Thread saver = Thread.ofVirtual().name(id + "-cursor").start(this::saveLoop);
            // The feed is read on its own thread: a halt on a lane must end the pass even while no event comes.
            java.util.concurrent.CompletableFuture<Throwable> ended = new java.util.concurrent.CompletableFuture<>();
            Thread reader = Thread.ofVirtual().name(id + "-feed").start(() -> ended.complete(readFeed()));
            Throwable failure;
            try {
                failure = awaitEnd(ended);
            } catch (InterruptedException e) {
                haltAt(Long.MIN_VALUE);
                closeFeed();
                reader.interrupt();
                lanes.stop();
                saver.interrupt();
                saveNow();
                throw e;
            }
            if (halted.get()) {
                closeFeed();
                window.awaitBefore(haltedAt);
            } else {
                window.awaitDrained(halted);
            }
            lanes.stop();
            saver.interrupt();
            saver.join();
            saveNow();
            return failure;
        }

        private Throwable awaitEnd(java.util.concurrent.CompletableFuture<Throwable> ended) throws InterruptedException {
            while (true) {
                try {
                    return ended.get(SAVE_EVERY_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException stillReading) {
                    if (halted.get()) {
                        return null;
                    }
                } catch (java.util.concurrent.ExecutionException impossible) {
                    return impossible.getCause();
                }
            }
        }

        private Throwable readFeed() {
            try {
                Store.Feed opened = store.observe(window.savable());
                feed.set(opened);
                if (readFailed && !readCounted) {
                    // The store answered again: an outage alone leaves nothing to show on a quiet feed.
                    registry.passed(id, readRef(window.savable()));
                    readFailed = false;
                }
                if (halted.get()) {
                    opened.close();
                }
                try {
                    Subscription.Event raw;
                    while ((raw = opened.next()) != null) {
                        step(raw);
                    }
                    return halted.get() ? null : new Store.Closed("the store ended the stream");
                } finally {
                    opened.close();
                }
            } catch (Halt | Failure.Stopped stopped) {
                return stopped;
            } catch (InterruptedException e) {
                return e;
            } catch (Throwable e) {
                // an Error too: a feed thread that died would leave the pass waiting for an end that never comes
                return halted.get() ? null : e;
            }
        }

        private void closeFeed() {
            Store.Feed open = feed.get();
            if (open != null) {
                open.close();
            }
        }

        private void step(Subscription.Event raw) throws InterruptedException {
            if (halted.get()) {
                throw new Halt();
            }
            long position = raw.position();
            Long after = window.after();
            if (after != null && position <= after) {
                return;
            }
            progressed = true;
            if (readFailed) {
                registry.passed(id, readRef(after));
                readFailed = false;
                readCounted = false;
            }
            if (raw.id().equals(skip)) {
                log.error("subscription {} passes over event {} ({}) as ops skip told it to", id, raw.id(), raw.type());
                window.pass(position);
                registry.skipped(id, raw.id());
                skip = null;
                return;
            }
            Class<?> type = definition.types().get(raw.type());
            if (type == null) {
                // Not a type any of its handlers takes: passed over, never a failure.
                window.pass(position);
                return;
            }
            Registry.EventRef ref = new Registry.EventRef(raw.id(), raw.type());
            Failure.Result<Object[]> prepared = Failure.valueOrHalt(registry, id, ref, () -> {
                Object event = decoder.decode(raw, type);
                return new Object[] {event, definition.key(event, raw)};
            });
            if (prepared.outcome() == Failure.Outcome.HALTED) {
                haltAt(position);
                throw new Halt();
            }
            Object event = prepared.value()[0];
            Object key = prepared.value()[1];
            if (key == null) {
                Failure.done(registry, id, ref);
                window.pass(position);
                return;
            }
            window.admit(position, halted);
            lanes.queue(key, () -> {
                // Entries after a halted event wait for the repair: the cursor stays before them.
                if (behindHalt(position)) {
                    return;
                }
                Failure.Outcome outcome = handled(ref, event, raw);
                if (outcome == null) {
                    return;
                }
                if (outcome == Failure.Outcome.HALTED) {
                    haltAt(position);
                    closeFeed();
                    return;
                }
                window.done(position);
            });
        }

        private void haltAt(long position) {
            haltedAt.accumulateAndGet(position, Math::min);
            halted.set(true);
            window.wake();
        }

        private boolean behindHalt(long position) {
            return position > haltedAt.get();
        }

        /**
         * Null only when the pass is stopping (shutdown, or a halt before this event). Anything else that escapes the
         * rule, a stray interrupt or a failed status write, is transient: the event is tried again, never dropped.
         */
        private Failure.Outcome handled(Registry.EventRef ref, Object event, Subscription.Event raw) {
            for (int attempt = 1; ; attempt++) {
                Throwable escaped;
                try {
                    return Failure.handleOrHalt(registry, id, ref, () -> {
                        if (behindHalt(raw.position())) {
                            throw new Failure.Stopped("subscription " + id + " halted");
                        }
                        definition.handle(event, raw);
                    });
                } catch (Throwable failure) {
                    escaped = failure;
                }
                if (stopping(raw)) {
                    return null;
                }
                boolean interrupted = Thread.interrupted() || Failure.interrupted(escaped);
                log.warn("subscription {} retries event {} (transient, {}): {}", id, raw.id(),
                        interrupted ? "interrupted while not stopping" : "not recorded", Failure.describe(escaped));
                try {
                    registry.retrying(id, ref, Failure.describe(escaped));
                } catch (Throwable unavailable) {
                    // the status store is out of reach too: the next attempt shows it
                }
                try {
                    Failure.pause.sleep(Failure.delay(attempt));
                } catch (InterruptedException stray) {
                    if (stopping(raw)) {
                        return null;
                    }
                }
            }
        }

        private boolean stopping(Subscription.Event raw) {
            return lanes.stopping() || behindHalt(raw.position());
        }

        private void saveLoop() {
            while (true) {
                try {
                    Thread.sleep(SAVE_EVERY_MS);
                } catch (InterruptedException stopped) {
                    return; // the pass saves once more when it ends
                }
                try {
                    saveNow();
                } catch (Throwable unexpected) {
                    log.error("subscription {} could not save its cursor; it tries again", id, unexpected);
                }
            }
        }

        private Long saved;

        private synchronized void saveNow() {
            Long target = window.savable();
            if (target == null || target.equals(saved)) {
                return;
            }
            try {
                cursor.save(id, target);
                saved = target;
            } catch (RuntimeException unavailable) {
                log.warn("subscription {} could not save its cursor at {}; it tries again: {}", id, target,
                        Failure.describe(unavailable));
            }
        }
    }

    /** The events in flight in stream order; the savable position is the end of their done, gap-free prefix. */
    static final class Window {

        private final TreeMap<Long, Boolean> open = new TreeMap<>();
        private final Long after;
        private Long savable;

        Window(Long after) {
            this.after = after;
            this.savable = after;
        }

        Long after() {
            return after;
        }

        /** Takes the event in; waits while the window is full. */
        synchronized void admit(long position, AtomicBoolean halted) throws InterruptedException {
            while (open.size() >= WINDOW && !halted.get()) {
                wait();
            }
            if (halted.get()) {
                throw new Halt();
            }
            open.put(position, false);
        }

        /** The event is done; returns the new savable position when the prefix grew. */
        synchronized Long done(long position) {
            open.put(position, true);
            Long moved = null;
            while (!open.isEmpty() && open.firstEntry().getValue()) {
                moved = open.pollFirstEntry().getKey();
            }
            if (moved != null) {
                savable = moved;
                notifyAll();
            }
            return moved;
        }

        /** An event with no lane is done as soon as it is taken. */
        synchronized void pass(long position) {
            done(position);
        }

        synchronized Long savable() {
            return savable;
        }

        synchronized void wake() {
            notifyAll();
        }

        /** Waits until every event before the oldest halt is done; a later halt further back moves the limit. */
        synchronized void awaitBefore(java.util.concurrent.atomic.AtomicLong limit) throws InterruptedException {
            while (open.headMap(limit.get()).containsValue(false)) {
                wait(SAVE_EVERY_MS);
            }
        }

        synchronized void awaitDrained(AtomicBoolean halted) throws InterruptedException {
            while (!open.isEmpty() && !halted.get()) {
                wait(SAVE_EVERY_MS);
            }
        }
    }

    /** {@value #IN_FLIGHT} lanes, each a virtual thread that runs its tasks in the order they were queued. */
    static final class Lanes {

        private final String id;
        private final Lane[] lanes = new Lane[IN_FLIGHT];

        Lanes(String id) {
            this.id = id;
        }

        private volatile boolean stopping;

        /** The pass is ending: a lane's interrupt from here on is the stop, not a stray one. */
        boolean stopping() {
            return stopping;
        }

        void queue(Object key, Runnable task) {
            int index = Math.floorMod(String.valueOf(key).hashCode(), IN_FLIGHT);
            Lane lane;
            synchronized (lanes) {
                if (lanes[index] == null) {
                    lanes[index] = new Lane(id + "-lane-" + index);
                }
                lane = lanes[index];
            }
            lane.queue.add(task);
        }

        /** Drops what is queued and ends every lane once its current task returns. */
        void stop() throws InterruptedException {
            stopping = true;
            Lane[] all;
            synchronized (lanes) {
                all = lanes.clone();
            }
            for (Lane lane : all) {
                if (lane != null) {
                    lane.queue.clear();
                    // A driver may swallow the interrupt mid-task; the sentinel still ends the lane.
                    lane.queue.add(END);
                    lane.thread.interrupt();
                }
            }
            for (Lane lane : all) {
                if (lane != null) {
                    lane.thread.join();
                }
            }
        }

        private static final Runnable END = () -> {};

        private static final class Lane {

            final LinkedBlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
            final Thread thread;

            // Only the END sentinel ends a lane: an interrupt or a task that throws must not leave its queue unserved.
            Lane(String name) {
                thread = Thread.ofVirtual().name(name).start(() -> {
                    while (true) {
                        Runnable task;
                        try {
                            task = queue.take();
                        } catch (InterruptedException interrupted) {
                            continue;
                        }
                        if (task == END) {
                            return;
                        }
                        try {
                            task.run();
                        } catch (Throwable escaped) {
                            log.error("CRITICAL: lane {} task failed outside the failure rule: {}", name, Failure.describe(escaped),
                                    Failure.loggable(escaped));
                        }
                    }
                });
            }
        }
    }
}
