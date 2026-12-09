package app.todo.support;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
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

    /**
     * One stored event as every store hands it out; {@code data} is the envelope {@code { payload, nimbusMeta }},
     * {@code hash} what the store chains it by (null for none) and {@code bytes} the size of its text.
     */
    public record Event(String id, String type, String subject, Instant time, Map<String, ?> data, String hash, long bytes) {

        public Event(String id, String type, String subject, Instant time, Map<String, ?> data) {
            this(id, type, subject, time, data, null, 0);
        }

        /** The size of a text in UTF-8, without writing it out. */
        static long bytes(String text) {
            long bytes = text.length();
            for (int i = 0; i < text.length(); i++) {
                char unit = text.charAt(i);
                // Half of a pair stands for two of its four bytes.
                bytes += unit < 0x80 ? 0 : unit < 0x800 || Character.isSurrogate(unit) ? 1 : 2;
            }
            return bytes;
        }

        public long position() {
            return Long.parseLong(id);
        }

        /** The event with its payload as the schema of its type reads it. */
        Event stated() {
            if (data == null || !(data.get("payload") instanceof Map<?, ?>)) {
                return this;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> payload = (Map<String, Object>) data.get("payload");
            Map<String, Object> read = EventSchemas.stated(type, payload);
            if (read == payload) {
                return this;
            }
            Map<String, Object> envelope = new java.util.LinkedHashMap<>(data);
            envelope.put("payload", read);
            return new Event(id, type, subject, time, envelope, hash, bytes);
        }

        /** The data the model declares, without its envelope. */
        @SuppressWarnings("unchecked")
        public Map<String, Object> payload() {
            return data != null && data.get("payload") instanceof Map<?, ?> payload ? (Map<String, Object>) payload : Map.of();
        }

        /** The row of the 1003 event window; a store without a sequence per subject has no playhead. */
        public Map<String, Object> row(Long playhead) {
            int slash = subject.indexOf('/', 1);
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("id", id);
            row.put("aggregate", slash < 0 ? subject.substring(1) : subject.substring(1, slash));
            row.put("aggregate_id", slash < 0 ? "" : subject.substring(slash + 1));
            row.put("playhead", playhead);
            row.put("event", type);
            row.put("payload", data == null ? null : data.get("payload"));
            row.put("recorded_on", Times.text(time));
            return row;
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

        /** False for an event that concerns nobody: it is passed over with a warning, whatever its payload holds. */
        default boolean takes(Event raw) {
            return true;
        }

        /** The lane key of a decoded event; null means it touches nothing and is done at once. */
        Object key(Object event, Event raw);

        void handle(Object event, Event raw);

        /** Boot, in both roles, once the read store answers: collections and indexes. */
        default void prepare() {}

        /** What runs beside the feed in the worker, until {@link #stop}. */
        default void begin() {}

        default void stop() {}
    }

    /** Turns an event's payload into the class its type names. */
    public interface Decoder {
        Object decode(Event raw, Class<?> type);
    }

    /** Lanes per subscription: events of one key share a lane, so they apply in stream order. */
    public static final int IN_FLIGHT = 16;

    /** Events taken in behind the oldest open one before the feed waits: bounds what a crash hands in again. */
    public static final int WINDOW = 1024;

    /** The feed waits too while the events from the oldest open one on have this many bytes: bounds memory. */
    public static final long WINDOW_BYTES = 67_108_864;

    /** What runs when the worker is told to stop may finish for this long. */
    public static final long STOP_DEADLINE_MS = 8_000;

    /** A cursor is saved on a stop for at most this long: a read store that does not answer must not hold up the end. */
    private static final long LAST_SAVE_MS = 1_500;

    /** The cursor is saved at most this often while events pass, and once when the feed stops. */
    public static final long SAVE_EVERY_MS = 100;

    /** How often a halted subscription looks for its repair. */
    public static final long RELEASE_POLL_MS = 1_000;

    /** An open event that holds the cursor this long without an answer is shown as retrying: the feed stands still. */
    public static final long STANDSTILL_MS = 30_000;

    private static final Logger log = LoggerFactory.getLogger(Subscription.class);

    public static volatile Decoder decoder;

    private final Definition definition;
    private final Store store;
    private final Registry registry;
    private final Cursor cursor;
    // A read failed after this cursor and none has gone through since.
    private volatile String readFailed;

    // The window of every feed this process reads.
    private static final Map<String, Window> READING = new java.util.concurrent.ConcurrentHashMap<>();

    public Subscription(Definition definition, Store store, Registry registry, Cursor cursor) {
        this.definition = definition;
        this.store = store;
        this.registry = registry;
        this.cursor = cursor;
    }

    /** The feed of a process manager as the timers ask for it. */
    public interface Feed {
        /** The position of the newest stored event, null for none. */
        Long newest();

        /** Up to where this worker has handled the feed, null before it reads. */
        Long reached();

        boolean running();
    }

    /** The feed of a process manager in this process, as its timers ask for it. */
    public static Feed feed(String id, Store store, Registry registry) {
        return new Feed() {
            @Override
            public Long newest() {
                return store.head();
            }

            @Override
            public Long reached() {
                Window window = READING.get(id);
                return window == null ? null : window.savable();
            }

            @Override
            public boolean running() {
                return READING.containsKey(id) && registry.running(id);
            }
        };
    }

    /** Raised inside the feed once the pass is over, to leave the read. */
    private static final class Over extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Over() {
            super(null, null, false, false);
        }
    }

    /** Runs until the thread is interrupted; what runs then may finish for {@link #STOP_DEADLINE_MS}. */
    public void run() throws InterruptedException {
        try {
            read();
        } finally {
            READING.remove(definition.id());
        }
    }

    private void read() throws InterruptedException {
        String id = definition.id();
        boolean registered = false;
        int tries = 0;
        while (true) {
            Cursor.Resume at;
            try {
                if (!registered) {
                    registry.register(id);
                    registered = true;
                }
                if (registry.isHalted(id)) {
                    READING.remove(id);
                    Failure.pause.sleep(RELEASE_POLL_MS);
                    registered = false;
                    continue;
                }
                at = cursor.resume(id);
                tries = 0;
            } catch (RuntimeException unavailable) {
                readFailed = "start";
                Failure.pause.sleep(Math.max(0, Failure.readOrHalt(registry, id, null, unavailable, ++tries)));
                continue;
            }
            new Pass(at).follow();
            registered = false;
        }
    }

    /** The feed from a cursor on until it halts or stops; a read that breaks off is opened again while the lanes work on. */
    private final class Pass {

        private final String id = definition.id();
        private final Window window;
        private final java.util.Set<String> skipped;
        // Skipped events this pass went by: the save that moves the cursor past them drops them.
        private final java.util.concurrent.ConcurrentSkipListMap<Long, String> passed = new java.util.concurrent.ConcurrentSkipListMap<>();
        private final Failure.Attempts attempts = new Failure.Attempts();
        private final Lanes lanes;
        private final AtomicReference<Store.Feed> feed = new AtomicReference<>();
        // The newest event that was taken in: a read goes on behind it, whatever the lanes still work on.
        private volatile Long taken;
        private volatile Registry.Gone gone;
        private volatile long openedAt;
        private final AtomicBoolean through = new AtomicBoolean();

        Pass(Cursor.Resume at) {
            this.window = new Window(at.position(), at.last(), attempts);
            this.taken = at.position();
            this.skipped = at.skipped();
            this.lanes = new Lanes(id);
            for (String event : skipped) {
                if (at.position() != null && Long.parseLong(event) <= at.position()) {
                    passed.put(Long.parseLong(event), event);
                }
            }
            READING.put(id, window);
        }

        void follow() throws InterruptedException {
            Thread saver = Thread.ofVirtual().name(id + "-cursor").start(this::saveLoop);
            // The feed is read on its own thread: a halt on a lane must end the pass even while no event comes.
            java.util.concurrent.CompletableFuture<Throwable> ended = new java.util.concurrent.CompletableFuture<>();
            Thread reader = Thread.ofVirtual().name(id + "-feed").start(() -> ended.complete(readFeed()));
            try {
                Throwable failure = awaitEnd(ended);
                end();
                while (!lanes.ended(SAVE_EVERY_MS)) {
                    showStandstill();
                }
                saver.interrupt();
                saver.join();
                saveNow();
                if (gone != null) {
                    throw gone;
                }
                if (failure != null) {
                    throw Failure.rethrow(failure);
                }
            } catch (InterruptedException stop) {
                end();
                lanes.ended(STOP_DEADLINE_MS);
                lanes.interrupt();
                reader.interrupt();
                saver.interrupt();
                Thread last = Thread.ofVirtual().name(id + "-last-save").start(this::saveNow);
                last.join(LAST_SAVE_MS);
                throw stop;
            }
        }

        /** Nothing is read, started or tried again from here on; what runs goes on. */
        private void end() {
            attempts.end();
            lanes.end();
            window.wake();
            Store.Feed open = feed.get();
            if (open != null) {
                open.close();
            }
        }

        private record Started(Registry.EventRef event, java.time.Instant at) {}

        // The events a handler works on now, whichever lane: any of them may be the one without an answer.
        private final Map<Long, Started> started = new java.util.concurrent.ConcurrentHashMap<>();

        private void showStandstill() {
            java.time.Instant limit = Times.clock.instant().minusMillis(STANDSTILL_MS);
            started.values().stream().filter(work -> !work.at().isAfter(limit))
                    .forEach(work -> registry.standstill(id, work.event(), "no progress for " + STANDSTILL_MS / 1_000 + " s", work.at()));
        }

        private Throwable awaitEnd(java.util.concurrent.CompletableFuture<Throwable> ended) throws InterruptedException {
            while (true) {
                try {
                    return ended.get(SAVE_EVERY_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException stillReading) {
                    if (attempts.over()) {
                        return null;
                    }
                    if (openedAt != 0 && System.nanoTime() - openedAt >= TimeUnit.MILLISECONDS.toNanos(Store.PROVEN_AFTER_MS)) {
                        wentThrough();
                    }
                    showStandstill();
                } catch (java.util.concurrent.ExecutionException impossible) {
                    return impossible.getCause();
                }
            }
        }

        private Throwable readFeed() {
            int tries = 0;
            try {
                while (!attempts.over()) {
                    Throwable failure = readOnce();
                    if (attempts.over()) {
                        return null;
                    }
                    tries = through.get() ? 1 : tries + 1;
                    readFailed = taken == null ? "start" : String.valueOf(taken);
                    long delay = Failure.readOrHalt(registry, id, taken, failure, tries);
                    if (delay < 0) {
                        return null;
                    }
                    attempts.pause(delay);
                }
                return null;
            } catch (Registry.Gone lost) {
                gone = lost;
                return null;
            } catch (Throwable e) {
                return attempts.over() ? null : e;
            }
        }

        // Returns what ended the read.
        private Throwable readOnce() {
            openedAt = 0;
            through.set(false);
            try {
                Cursor.compare(id, new Cursor.Resume(taken, window.prefix().last(), skipped), store);
                try (Store.Feed opened = store.observe(taken)) {
                    feed.set(opened);
                    openedAt = System.nanoTime();
                    if (Store.PROVEN_AFTER_MS == 0) {
                        wentThrough();
                    }
                    Subscription.Event raw;
                    while (!attempts.over() && (raw = opened.next()) != null) {
                        step(raw);
                        taken = taken == null ? raw.position() : Math.max(taken, raw.position());
                    }
                }
                return new Store.Closed("the store ended the stream");
            } catch (Registry.Gone lost) {
                throw lost;
            } catch (Throwable e) {
                // an Error too: a feed thread that died would leave the pass waiting for an end that never comes
                return e;
            }
        }

        // The store has answered whole, not only opened: a read that failed before is over, and so is what a stopped worker left.
        private void wentThrough() {
            if (through.getAndSet(true)) {
                return;
            }
            registry.connected(id);
            String failed = readFailed;
            if (failed != null) {
                registry.passed(id, new Registry.EventRef(failed, Registry.READ_AFTER));
                readFailed = null;
            }
        }

        private void step(Subscription.Event raw) throws InterruptedException {
            window.awaitRoom();
            long position = raw.position();
            if (taken != null && position <= taken) {
                return;
            }
            wentThrough();
            Cursor.Last last = raw.hash() == null ? null : new Cursor.Last(raw.id(), raw.hash());
            Class<?> type = definition.types().get(raw.type());
            if (type == null) {
                // Not a type any of its handlers takes: passed over, never a failure.
                window.pass(position, last, 0);
                return;
            }
            if (skipped.contains(raw.id())) {
                log.warn("subscription {} passes over event {} ({}), which an operator skipped", id, raw.id(), raw.type());
                passed.put(position, raw.id());
                window.pass(position, last, raw.bytes());
                return;
            }
            Registry.EventRef ref = new Registry.EventRef(raw.id(), raw.type());
            Failure.Outcome<Work> prepared = Failure.valueOrHalt(registry, id, ref, attempts, () -> {
                Subscription.Event stated = raw.stated();
                if (!definition.takes(stated)) {
                    log.warn("subscription {} passes over event {} ({}): it belongs to no instance", id, raw.id(), raw.type());
                    return new Work(stated, null, null);
                }
                Object event = decoder.decode(stated, type);
                return new Work(stated, event, definition.key(event, stated));
            });
            if (prepared.end() == Failure.End.HALTED) {
                end();
                throw new Over();
            }
            Work work = prepared.value();
            if (work == null || work.key() == null) {
                if (prepared.troubled() || registry.isTroubled(id, ref)) {
                    registry.passed(id, ref);
                }
                window.pass(position, last, raw.bytes());
                return;
            }
            window.admit(position, last, raw.bytes());
            lanes.queue(String.valueOf(work.key()), () -> {
                Failure.End end = handled(ref, work, prepared.troubled());
                if (end == Failure.End.HALTED) {
                    end();
                } else if (end != null) {
                    window.done(position);
                }
            });
        }

        private record Work(Subscription.Event raw, Object event, Object key) {}

        /**
         * How the event ended, null when the pass is over before it did. Anything else that escapes the rule is
         * transient: the event is tried again, never dropped.
         */
        private Failure.End handled(Registry.EventRef ref, Work work, boolean troubled) {
            for (int attempt = 1; ; attempt++) {
                Throwable escaped;
                try {
                    return Failure.handleOrHalt(registry, id, ref, attempts, troubled || attempt > 1, () -> {
                        started.put(work.raw().position(), new Started(ref, Times.clock.instant()));
                        try {
                            definition.handle(work.event(), work.raw());
                        } catch (Throwable failure) {
                            // A handler that swallows the stop fails for another reason: that is not its failure.
                            throw lanes.interrupted() ? new Failure.Stopped("subscription " + id + " stops") : Failure.rethrow(failure);
                        } finally {
                            started.remove(work.raw().position());
                        }
                    }) ? Failure.End.DONE : Failure.End.HALTED;
                } catch (Registry.Gone lost) {
                    gone = lost;
                    end();
                    return null;
                } catch (Throwable failure) {
                    escaped = failure;
                }
                if (attempts.over()) {
                    return null;
                }
                boolean interrupted = Thread.interrupted() || Failure.interrupted(escaped);
                log.warn("subscription {} retries event {} (transient, {}): {}", id, ref.id(),
                        interrupted ? "interrupted while not stopping" : "not recorded", Failure.describe(escaped));
                registry.retrying(id, ref, Failure.describe(escaped), registry.failuresOf(id, ref));
                try {
                    attempts.pause(Failure.delay(attempt));
                } catch (InterruptedException stray) {
                    Thread.interrupted();
                } catch (Failure.Stopped over) {
                    return null;
                }
            }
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
        private final ReentrantLock saving = new ReentrantLock();

        private void saveNow() {
            saving.lock();
            try {
                Window.Prefix target = window.prefix();
                if (target.position() == null || target.position().equals(saved) || target.position().equals(window.after())) {
                    return;
                }
                Map<Long, String> behind = new TreeMap<>(passed.headMap(target.position(), true));
                cursor.save(id, target.position(), target.last(), behind.values());
                passed.keySet().removeAll(behind.keySet());
                saved = target.position();
            } catch (RuntimeException unavailable) {
                log.warn("subscription {} could not save its cursor at {}; it tries again: {}", id, window.savable(),
                        Failure.describe(unavailable));
            } finally {
                saving.unlock();
            }
        }
    }

    /**
     * The events in stream order from the oldest open one on; the savable position is the end of the done, gap-free
     * prefix before them. A lock and not a monitor, as everywhere in this runtime: a virtual thread waiting in a
     * monitor keeps its carrier.
     */
    static final class Window {

        /** The newest position with everything before it done, and the newest of those events that has a hash. */
        record Prefix(Long position, Cursor.Last last) {}

        private record Entry(Cursor.Last last, long bytes, boolean open) {}

        private final ReentrantLock lock = new ReentrantLock();
        private final Condition moved = lock.newCondition();
        private final TreeMap<Long, Entry> entries = new TreeMap<>();
        private final Failure.Attempts attempts;
        private final Long after;
        private long bytes;
        private volatile Prefix prefix;

        Window(Long after, Cursor.Last last, Failure.Attempts attempts) {
            this.after = after;
            this.prefix = new Prefix(after, last);
            this.attempts = attempts;
        }

        Long after() {
            return after;
        }

        /** Waits while the window is full; the oldest open event is not behind itself. */
        void awaitRoom() throws InterruptedException {
            lock.lock();
            try {
                while (!attempts.over() && (entries.size() > WINDOW || bytes >= WINDOW_BYTES)) {
                    moved.await();
                }
                if (attempts.over()) {
                    throw new Over();
                }
            } finally {
                lock.unlock();
            }
        }

        void admit(long position, Cursor.Last last, long size) {
            lock.lock();
            try {
                entries.put(position, new Entry(last, size, true));
                bytes += size;
            } finally {
                lock.unlock();
            }
        }

        void done(long position) {
            lock.lock();
            try {
                Entry entry = entries.get(position);
                entries.put(position, new Entry(entry.last(), entry.bytes(), false));
                settle();
            } finally {
                lock.unlock();
            }
        }

        /** An event with no lane is done as soon as it is taken. */
        void pass(long position, Cursor.Last last, long size) {
            lock.lock();
            try {
                entries.put(position, new Entry(last, size, false));
                bytes += size;
                settle();
            } finally {
                lock.unlock();
            }
        }

        private void settle() {
            boolean grew = false;
            while (!entries.isEmpty() && !entries.firstEntry().getValue().open()) {
                Map.Entry<Long, Entry> first = entries.pollFirstEntry();
                bytes -= first.getValue().bytes();
                prefix = new Prefix(first.getKey(), first.getValue().last() == null ? prefix.last() : first.getValue().last());
                grew = true;
            }
            if (grew) {
                moved.signalAll();
            }
        }

        Prefix prefix() {
            return prefix;
        }

        Long savable() {
            return prefix.position();
        }

        void wake() {
            lock.lock();
            try {
                moved.signalAll();
            } finally {
                lock.unlock();
            }
        }
    }

    /** The tasks of one key run in order, those of other keys side by side, {@value #IN_FLIGHT} keys at once. */
    static final class Lanes {

        private final String id;
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition freed = lock.newCondition();
        // The keys at work, each with the tasks behind the one that runs.
        private final Map<String, java.util.ArrayDeque<Runnable>> queues = new java.util.HashMap<>();
        private final java.util.Set<Thread> threads = new java.util.HashSet<>();
        private boolean over;
        private volatile boolean interrupted;

        Lanes(String id) {
            this.id = id;
        }

        /** The time of the stop is over: what a lane throws from here on is the interrupt, not a failure. */
        boolean interrupted() {
            return interrupted;
        }

        /** Waits while {@value #IN_FLIGHT} other keys are at work. */
        void queue(String key, Runnable task) throws InterruptedException {
            lock.lock();
            try {
                while (!over && !queues.containsKey(key) && queues.size() >= IN_FLIGHT) {
                    freed.await();
                }
                if (over) {
                    return;
                }
                java.util.ArrayDeque<Runnable> queued = queues.get(key);
                if (queued != null) {
                    queued.add(task);
                    return;
                }
                java.util.ArrayDeque<Runnable> queue = new java.util.ArrayDeque<>(List.of(task));
                queues.put(key, queue);
                Thread lane = Thread.ofVirtual().name(id + "-lane-" + key).unstarted(() -> drain(key, queue));
                threads.add(lane);
                lane.start();
            } finally {
                lock.unlock();
            }
        }

        private void drain(String key, java.util.ArrayDeque<Runnable> queue) {
            while (true) {
                Runnable task;
                lock.lock();
                try {
                    task = over ? null : queue.poll();
                    if (task == null) {
                        queues.remove(key);
                        threads.remove(Thread.currentThread());
                        freed.signalAll();
                        return;
                    }
                } finally {
                    lock.unlock();
                }
                try {
                    task.run();
                } catch (Throwable escaped) {
                    log.error("CRITICAL: lane {} of {} failed outside the failure rule: {}", key, id, Failure.describe(escaped),
                            Failure.loggable(escaped));
                }
            }
        }

        /** Drops what is queued; every lane ends once its current task returns. */
        void end() {
            lock.lock();
            try {
                over = true;
                freed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        /** True once every lane has ended, after at most {@code millis}. */
        boolean ended(long millis) throws InterruptedException {
            long left = TimeUnit.MILLISECONDS.toNanos(millis);
            lock.lock();
            try {
                while (!threads.isEmpty() && left > 0) {
                    left = freed.awaitNanos(left);
                }
                return threads.isEmpty();
            } finally {
                lock.unlock();
            }
        }

        /** Ends what is still running, and gives it a moment to leave. */
        void interrupt() throws InterruptedException {
            lock.lock();
            try {
                interrupted = true;
                threads.forEach(Thread::interrupt);
            } finally {
                lock.unlock();
            }
            ended(SAVE_EVERY_MS);
        }
    }
}
