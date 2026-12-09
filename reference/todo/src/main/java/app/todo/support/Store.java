package app.todo.support;

import com.opencqrs.esdb.client.ClientException;
import java.io.BufferedReader;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/**
 * The event store port on EventSourcingDB: the only class besides the framework's command router that talks
 * to the store. Reads, the feed, boundary queries and the probe go over the v2 HTTP API, and so does the router.
 */
public final class Store {

    /** Silence this long ends any call as an outage: no answer begun, or no line on an open answer (heartbeats come every second). */
    public static final long STALL_MS = 10_000;

    /** How long a command may keep writing again after a race it lost. */
    public static final long WRITE_DEADLINE_MS = 20_000;

    /** An opened stream proves nothing yet: one that stays open this long does, as an event does. */
    static final long PROVEN_AFTER_MS = STALL_MS;

    private static final java.util.concurrent.ScheduledExecutorService STALL_WATCH =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(task -> {
                Thread thread = new Thread(task, "stall-watch");
                thread.setDaemon(true);
                return thread;
            });

    private final HttpClient http = httpClient().connectTimeout(Duration.ofMillis(STALL_MS)).build();
    private final URI base;
    private final String token;
    private final ObjectMapper json;

    public Store(URI base, String token, ObjectMapper json) {
        this.base = base;
        this.token = token;
        this.json = json;
    }

    /**
     * The store refused a request: by the code of an {@code error} item, or by its status, then without a code. The
     * framework makes a ConcurrencyException of a 409, so a failed precondition tells it that one; the app goes by the code.
     */
    public static final class Rejected extends ClientException.HttpException.HttpClientException {
        private static final long serialVersionUID = 1L;

        private final int status;
        private final String code;

        public Rejected(int status, String body) {
            super(status + " " + body, status);
            this.status = status;
            this.code = null;
        }

        private Rejected(String code, String description) {
            super(code + ": " + description, PRECONDITION_VIOLATED.equals(code) ? 409 : 200);
            this.status = 200;
            this.code = code;
        }

        /** The refusal the data of an {@code error} item describes. */
        static Rejected of(Object data) {
            Map<?, ?> error = data instanceof Map<?, ?> map ? map : Map.of();
            String code = String.valueOf(error.get("code"));
            return new Rejected(code.substring(code.lastIndexOf('/') + 1), String.valueOf(error.get("description")));
        }

        /** The status on the wire. */
        public int status() {
            return status;
        }

        /** The last part of the error code, or null when the status alone refused. */
        public String code() {
            return code;
        }
    }

    /** The store ended the stream (shutting down, restarting, a clean end): read again from the cursor. */
    public static final class Closed extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public Closed(String message) {
            super(message);
        }

        public Closed(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** One equality selector of a boundary: an event type and the payload fields it must carry. */
    public record Clause(String type, Map<String, Object> fields) {}

    /** EventSourcingDB checks its own hash chain, so {@code ops verify} belongs to the other store. */
    public static final boolean VERIFIES = false;

    public static Map<String, Object> verify() {
        throw new UnsupportedOperationException("EventSourcingDB checks its own hash chain");
    }

    /** An open feed: {@code next} blocks for the next event, null once closed. */
    public interface Feed extends AutoCloseable {
        Subscription.Event next() throws InterruptedException;

        @Override
        void close();
    }

    // ---- the store's own answer ----------------------------------------------------------------

    private static final String PRECONDITION_VIOLATED = "precondition-violated";

    // A lost race, and a store that takes no writes now.
    private static final Set<String> TRANSIENT_CODES = Set.of(PRECONDITION_VIOLATED, "server-shutting-down", "store-read-only",
            "disk-full", "restore-in-progress", "store-failed", "indexes-rebuilding");
    private static final Set<String> MISCONFIGURED_CODES = Set.of("license-invalid", "capacity-exceeded");

    /** What one link of a cause chain says, null when it is not this store's. A code decides before the status does. */
    public static Failure.Kind classify(Throwable cause) {
        if (cause instanceof Closed) {
            return Failure.Kind.TRANSIENT;
        }
        String code = code(cause);
        if (code != null) {
            return TRANSIENT_CODES.contains(code) ? Failure.Kind.TRANSIENT : Failure.Kind.FATAL;
        }
        Integer status = status(cause);
        if (status == null) {
            return null;
        }
        return status == 429 || status >= 500 ? Failure.Kind.TRANSIENT : Failure.Kind.FATAL;
    }

    private static String code(Throwable cause) {
        return cause instanceof Rejected rejected ? rejected.code() : null;
    }

    private static Integer status(Throwable cause) {
        return cause instanceof Rejected rejected ? (Integer) rejected.status()
                : cause instanceof ClientException.HttpException http ? (Integer) http.getStatusCode() : null;
    }

    /** True for a lost race only: a precondition of the write did not hold. */
    public static boolean lostRace(Throwable failure) {
        return Failure.causes(failure).stream().anyMatch(cause -> PRECONDITION_VIOLATED.equals(code(cause)));
    }

    // The store takes an event up to a size of its own, and a query too: the key of a boundary is in it.
    private static final Set<String> TOO_LARGE_CODES = Set.of("event-too-large", "query-too-long");

    public static boolean tooLarge(Throwable failure) {
        return Failure.causes(failure).stream().anyMatch(cause -> {
            String code = code(cause);
            return code == null ? Integer.valueOf(413).equals(status(cause)) : TOO_LARGE_CODES.contains(code);
        });
    }

    /** One link that says the store does not take the token or the licence, or is no EventSourcingDB. */
    public static boolean misconfigured(Throwable cause) {
        String code = code(cause);
        Integer status = status(cause);
        return cause instanceof NotAnEventStore || (code != null && MISCONFIGURED_CODES.contains(code))
                || (status != null && (status == 401 || status == 403));
    }

    private static final tools.jackson.databind.json.JsonMapper ITEMS = tools.jackson.databind.json.JsonMapper.builder().build();
    private static final byte[] EVENT_ITEM = "{\"type\":\"event\"".getBytes(StandardCharsets.UTF_8);

    /** Judges the items of a finite answer as they come: a refusal is thrown, and so is an answer without its {@code end}. */
    static final class Items {
        // The line that has begun, until it shows itself as an event: those need no parsing here, and almost every item is one.
        private final java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
        private boolean event;
        private boolean ended;

        void take(byte[] bytes) {
            for (int at = 0, end; at < bytes.length; at = end + 1) {
                end = at;
                while (end < bytes.length && bytes[end] != '\n') {
                    end++;
                }
                if (line.size() == 0 && java.util.Arrays.mismatch(bytes, at, end, EVENT_ITEM, 0, EVENT_ITEM.length) == EVENT_ITEM.length) {
                    event = true;
                } else if (!event) {
                    int begun = line.size();
                    line.write(bytes, at, end - at);
                    event = begun < EVENT_ITEM.length && line.size() >= EVENT_ITEM.length
                            && java.util.Arrays.equals(line.toByteArray(), 0, EVENT_ITEM.length, EVENT_ITEM, 0, EVENT_ITEM.length);
                }
                if (end < bytes.length) {
                    read();
                }
            }
        }

        void finish() throws EOFException {
            boolean half = line.size() > 0 && line.toByteArray()[0] == '{';
            try {
                read();
            } catch (JacksonException broken) {
                if (half) {
                    throw cutOff();
                }
                throw broken;
            }
            if (!ended) {
                throw cutOff();
            }
        }

        private void read() {
            String text = event ? "" : line.toString(StandardCharsets.UTF_8);
            line.reset();
            event = false;
            if (text.isBlank()) {
                return;
            }
            Map<?, ?> item = ITEMS.readValue(text, Map.class);
            if ("error".equals(item.get("type"))) {
                throw Rejected.of(item.get("data"));
            }
            ended |= "end".equals(item.get("type"));
        }
    }

    private static EOFException cutOff() {
        return new EOFException("the answer of the store was cut off");
    }

    // ---- the port -------------------------------------------------------------------------------

    /** Every event of one subject, oldest first. */
    public List<Subscription.Event> load(String subject) {
        List<Subscription.Event> events = new ArrayList<>();
        lines("data/read-events", Map.of("subject", subject, "options", Map.of("recursive", false)), line -> {
            if ("event".equals(line.get("type"))) {
                events.add(event(line.get("data")));
            }
            return true;
        });
        return events;
    }

    /** Appends events on a subject, each precondition in the store's own form. */
    public void append(List<Map<String, Object>> events, List<Map<String, Object>> preconditions) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("events", events);
        body.put("preconditions", preconditions);
        request("POST", "data/write-events", body, HttpResponse.BodyHandlers.ofString());
    }

    /** The feed of every event after {@code after} (all of them for null), followed live. */
    public Feed observe(Long after) {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("recursive", true);
        if (after != null) {
            options.put("lowerBound", Map.of("id", String.valueOf(after), "type", "exclusive"));
        }
        HttpResponse<InputStream> response = request("QUERY", "data/observe-events", Map.of("subject", "/", "options", options),
                HttpResponse.BodyHandlers.ofInputStream());
        Silence body = new Silence(response.body());
        return new Feed() {
            private volatile boolean closed;

            @Override
            public Subscription.Event next() {
                while (!closed) {
                    String text;
                    try {
                        text = body.readLine();
                    } catch (IOException e) {
                        if (closed) {
                            return null;
                        }
                        if (body.stalled()) {
                            throw new Closed("the store sent nothing for " + STALL_MS / 1_000 + " s");
                        }
                        if (Failure.transportRefused(e)) {
                            throw new UncheckedIOException("the feed broke off", e);
                        }
                        throw new Closed("the feed broke off", e);
                    }
                    if (text == null) {
                        if (closed) {
                            return null;
                        }
                        if (body.stalled()) {
                            throw new Closed("the store sent nothing for " + STALL_MS / 1_000 + " s");
                        }
                        throw new Closed("the store ended the stream");
                    }
                    if (text.isBlank()) {
                        continue;
                    }
                    Map<String, Object> line;
                    try {
                        line = parse(text);
                    } catch (JacksonException broken) {
                        if (body.brokeOff(text)) {
                            throw new Closed("the feed broke off", broken);
                        }
                        throw broken;
                    }
                    switch (String.valueOf(line.get("type"))) {
                        case "event" -> {
                            return event(line.get("data"), Subscription.Event.bytes(text));
                        }
                        case "error" -> {
                            Rejected refused = Rejected.of(line.get("data"));
                            throw classify(refused) == Failure.Kind.TRANSIENT
                                    ? new Closed("the store ended the stream: " + refused.getMessage(), refused) : refused;
                        }
                        default -> {
                            // heartbeats and lines of kinds this client does not know
                        }
                    }
                }
                return null;
            }

            @Override
            public void close() {
                closed = true;
                body.close();
            }
        };
    }

    /** The newest event's position, or null for an empty store. */
    public Long head() {
        Long[] newest = {null};
        lines("data/read-events",
                Map.of("subject", "/", "options", Map.of("recursive", true, "order", "antichronological")),
                line -> {
                    if ("event".equals(line.get("type"))) {
                        newest[0] = event(line.get("data")).position();
                        return false;
                    }
                    return true;
                });
        return newest[0];
    }

    /** The hash of the event at a position, or null when there is none. */
    public String hashAt(long position) {
        String[] hash = {null};
        Map<String, Object> bound = Map.of("id", String.valueOf(position), "type", "inclusive");
        lines("data/read-events", Map.of("subject", "/", "options", Map.of("recursive", true, "lowerBound", bound, "upperBound", bound)), line -> {
            if ("event".equals(line.get("type"))) {
                hash[0] = event(line.get("data")).hash();
            }
            return true;
        });
        return hash[0];
    }

    /** The events any of the clauses selects, oldest first. */
    public List<Subscription.Event> query(List<Clause> clauses) {
        List<Subscription.Event> events = new ArrayList<>();
        if (clauses.isEmpty()) {
            return events;
        }
        String query = "FROM e IN events WHERE " + selector(clauses) + " PROJECT INTO e";
        lines("data/run-eventql-query", Map.of("query", query), line -> {
            if ("row".equals(line.get("type"))) {
                events.add(event(((Map<?, ?>) line.get("data")).get("value")));
            }
            return true;
        });
        events.sort(java.util.Comparator.comparingLong(Subscription.Event::position));
        return events;
    }

    /** The store's EventQL for the clauses. */
    public static String selector(List<Clause> clauses) {
        List<String> any = new ArrayList<>();
        for (Clause clause : clauses) {
            List<String> all = new ArrayList<>();
            all.add("e.type == " + literal(clause.type()));
            clause.fields().forEach((field, value) -> {
                all.add("e.data.payload." + field + " == " + literal(value));
            });
            any.add("(" + String.join(" AND ", all) + ")");
        }
        return "(" + String.join(" OR ", any) + ")";
    }

    // EventQL knows the escapes of these four characters alone and takes every other one as it is, so this is not JSON.
    static String literal(Object value) {
        if (value instanceof Number number) {
            return new java.math.BigDecimal(number.toString()).toPlainString();
        }
        if (value instanceof Boolean) {
            return value.toString();
        }
        if (value instanceof String text) {
            return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\"";
        }
        throw new Write.UnsafeKeyException();
    }

    /** What EventSourcingDB answers a token it takes; every client SDK reads the same. */
    static final String TOKEN_VERIFIED = "io.eventsourcingdb.api.token-verified";

    /** A server that answered the probe, but not as EventSourcingDB does: the URL names something else. */
    public static final class NotAnEventStore extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public NotAnEventStore(String message) {
            super(message);
        }
    }

    /** An authenticated call: the store must take the token and answer as EventSourcingDB, its body read under STALL_MS. */
    public boolean probe() {
        HttpResponse<InputStream> response = request("POST", "system/verify-token", Map.of(), HttpResponse.BodyHandlers.ofInputStream());
        StringBuilder answer = new StringBuilder();
        try (Silence reader = new Silence(response.body())) {
            String text;
            while ((text = reader.readLine()) != null) {
                answer.append(text);
            }
            if (reader.stalled()) {
                throw new UncheckedIOException(new java.net.http.HttpTimeoutException(
                        "the store sent nothing for " + STALL_MS / 1_000 + " s (verify-token)"));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to read verify-token", e);
        }
        Map<?, ?> item = Map.of();
        try {
            // An error item has an end after it, so only the first value is read.
            if (json.readerFor(Object.class).without(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readValue(answer.toString()) instanceof Map<?, ?> map) {
                item = map;
            }
        } catch (JacksonException notJson) {
            // a body that is no JSON is no store's answer
        }
        if ("error".equals(item.get("type"))) {
            throw Rejected.of(item.get("data"));
        }
        Object type = item.get("data") instanceof Map<?, ?> verified ? verified.get("type") : null;
        if (!TOKEN_VERIFIED.equals(type)) {
            throw new NotAnEventStore("not an EventSourcingDB: " + base + " answered the token check without " + TOKEN_VERIFIED);
        }
        return true;
    }

    /** The newest {@code count} events, newest first, in the row shape of 1003. */
    public List<Map<String, Object>> recent(int count) {
        List<Map<String, Object>> rows = new ArrayList<>();
        lines("data/read-events",
                Map.of("subject", "/", "options", Map.of("recursive", true, "order", "antichronological")),
                line -> {
                    if ("event".equals(line.get("type"))) {
                        rows.add(event(line.get("data")).row(null));
                    }
                    return rows.size() < count;
                });
        return rows;
    }

    /** EventSourcingDB keeps its own layout: nothing to create. */
    public void prepare() {}

    // ---- HTTP -----------------------------------------------------------------------------------

    private interface Line {
        boolean take(Map<String, Object> line);
    }

    private void lines(String endpoint, Object body, Line each) {
        HttpResponse<InputStream> response = request("QUERY", endpoint, body, HttpResponse.BodyHandlers.ofInputStream());
        boolean ended = false;
        Rejected refused = null;
        try (Silence reader = new Silence(response.body())) {
            String text;
            // Read on after the last item, so the connection can be used again.
            while ((text = reader.readLine()) != null) {
                if (text.isBlank()) {
                    continue;
                }
                Map<String, Object> line;
                try {
                    line = parse(text);
                } catch (JacksonException broken) {
                    if (reader.brokeOff(text)) {
                        break;
                    }
                    throw broken;
                }
                if ("end".equals(line.get("type"))) {
                    ended = true;
                } else if ("error".equals(line.get("type"))) {
                    refused = Rejected.of(line.get("data"));
                } else if (refused == null && !each.take(line)) {
                    return;
                }
            }
            if (refused == null && reader.stalled()) {
                throw new UncheckedIOException(new java.net.http.HttpTimeoutException(
                        "the store sent nothing for " + STALL_MS / 1_000 + " s (" + endpoint + ")"));
            }
            if (refused == null && !ended) {
                throw cutOff();
            }
        } catch (IOException e) {
            if (refused == null) {
                throw new UncheckedIOException("failed to read " + endpoint, e);
            }
        }
        if (refused != null) {
            throw refused;
        }
    }

    private <T> HttpResponse<T> request(String method, String endpoint, Object body, HttpResponse.BodyHandler<T> handler) {
        HttpRequest request = HttpRequest.newBuilder(base.resolve("/api/v2/" + endpoint))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
        HttpResponse<T> response;
        try {
            response = http.send(request, handler);
        } catch (IOException e) {
            // What the answer itself said comes wrapped: a refusal, or a body that is no answer of this store.
            if (e.getCause() instanceof Rejected refused) {
                throw refused;
            }
            if (e.getCause() instanceof JacksonException unreadable) {
                throw unreadable;
            }
            throw new UncheckedIOException("the store is out of reach (" + endpoint + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failure.Stopped("interrupted while calling the store");
        }
        if (response.statusCode() != 200) {
            throw new Rejected(response.statusCode(), text(response.body()).strip());
        }
        return response;
    }

    /** The lines of an answer; a wait for the next line longer than STALL_MS closes the answer and marks it stalled. */
    private static final class Silence implements AutoCloseable {
        private final InputStream body;
        private final BufferedReader reader;
        private final java.util.concurrent.ScheduledFuture<?> watch;
        // Set while a read waits for the store's next line.
        private volatile long waitingSince;
        private volatile boolean stalled;

        Silence(InputStream body) {
            this.body = body;
            this.reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
            this.watch = STALL_WATCH.scheduleAtFixedRate(() -> {
                long since = waitingSince;
                if (since != 0 && System.nanoTime() - since > STALL_MS * 1_000_000 && !stalled) {
                    stalled = true;
                    closeBody();
                }
            }, 1, 1, java.util.concurrent.TimeUnit.SECONDS);
        }

        String readLine() throws IOException {
            try {
                waitingSince = System.nanoTime();
                return reader.readLine();
            } catch (IOException closed) {
                // The watch closing a silent answer can surface as a read error: it is the stall, an outage.
                if (stalled) {
                    throw new java.net.http.HttpTimeoutException("the store sent nothing for " + STALL_MS / 1_000 + " s");
                }
                throw closed;
            } finally {
                waitingSince = 0;
            }
        }

        boolean stalled() {
            return stalled;
        }

        /** True when this line, which is no JSON, is the half of an item the answer ended in. */
        boolean brokeOff(String line) {
            try {
                return line.startsWith("{") && readLine() == null;
            } catch (IOException ended) {
                return true;
            }
        }

        @Override
        public void close() {
            watch.cancel(false);
            closeBody();
        }

        private void closeBody() {
            try {
                body.close();
            } catch (IOException ignored) {
                // already gone
            }
        }
    }

    /** A finite answer, handed on as it comes; it ends well only when {@link Items} found nothing wrong. */
    private static final class Whole<T> implements HttpResponse.BodySubscriber<T> {
        private final HttpResponse.BodySubscriber<T> reader;
        private final Items items;
        private final long until;
        private final java.util.concurrent.CompletableFuture<T> result = new java.util.concurrent.CompletableFuture<>();
        private volatile long heard = System.nanoTime();
        // While the reader works, and after the last byte, what takes time is this app and not the store.
        private volatile boolean working;
        private Throwable failure;

        private Whole(HttpResponse.BodySubscriber<T> reader, boolean judged, long until) {
            this.reader = reader;
            this.items = judged ? new Items() : null;
            this.until = until;
        }

        /** A read may take as long as the store goes on sending. */
        static <T> HttpResponse.BodyHandler<T> read(HttpResponse.BodyHandler<T> handler) {
            return answer -> new Whole<>(handler.apply(answer), answer.statusCode() == 200, 0);
        }

        /** A write ends within STALL_MS of its sending: the store may send heartbeats while it is slow. */
        static <T> HttpResponse.BodyHandler<T> written(HttpResponse.BodyHandler<T> handler) {
            long until = System.nanoTime() + STALL_MS * 1_000_000;
            return answer -> new Whole<>(handler.apply(answer), answer.statusCode() == 200, until);
        }

        private boolean late() {
            long now = System.nanoTime();
            return !working && (until == 0 ? now - heard > STALL_MS * 1_000_000 : now - until > 0);
        }

        @Override
        public java.util.concurrent.CompletionStage<T> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
            var watch = STALL_WATCH.scheduleAtFixedRate(() -> {
                if (late() && result.completeExceptionally(
                        new java.net.http.HttpTimeoutException("the store did not answer in " + STALL_MS / 1_000 + " s"))) {
                    subscription.cancel();
                }
            }, 1, 1, java.util.concurrent.TimeUnit.SECONDS);
            result.whenComplete((value, failed) -> watch.cancel(false));
            reader.onSubscribe(new java.util.concurrent.Flow.Subscription() {
                @Override
                public void request(long count) {}

                @Override
                public void cancel() {}
            });
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<java.nio.ByteBuffer> buffers) {
            // After a failure the rest is only read, so the connection can be used again.
            if (failure == null) {
                working = true;
                try {
                    for (java.nio.ByteBuffer buffer : buffers) {
                        byte[] bytes = new byte[buffer.remaining()];
                        buffer.duplicate().get(bytes);
                        if (items != null) {
                            items.take(bytes);
                        }
                    }
                    reader.onNext(buffers);
                } catch (Throwable failed) {
                    failure = failed;
                }
            }
            heard = System.nanoTime();
            working = false;
        }

        @Override
        public void onError(Throwable failed) {
            result.completeExceptionally(failure == null ? failed : failure);
        }

        @Override
        public void onComplete() {
            working = true;
            try {
                if (failure == null && items != null) {
                    items.finish();
                }
                if (failure == null) {
                    reader.onComplete();
                }
            } catch (Throwable failed) {
                failure = failed;
            }
            if (failure != null) {
                result.completeExceptionally(failure);
                return;
            }
            reader.getBody().whenComplete((value, failed) -> {
                if (failed == null) {
                    result.complete(value);
                } else {
                    result.completeExceptionally(failed);
                }
            });
        }
    }

    /** Reads the v2 items for the framework's client, which looks for those of v1. {@link Whole} judges the answer. */
    public static final class FrameworkMarshaller extends com.opencqrs.esdb.client.jackson.JacksonMarshaller {
        private final ObjectMapper json;

        public FrameworkMarshaller(ObjectMapper json) {
            super(json);
            this.json = json;
        }

        record Item(String type, Stored data) {}

        record Stored(String source, String subject, String type, Map<String, ?> data, String specversion, String id, Instant time,
                String datacontenttype, String hash, String predecessorhash) {}

        @Override
        public ResponseElement fromReadOrObserveResponseLine(String line) {
            if (line.isBlank()) {
                return new ResponseElement.Heartbeat();
            }
            try {
                Item item = json.readValue(line, Item.class);
                // The client passes over a heartbeat, and so it does over the end of the answer.
                if (!"event".equals(item.type())) {
                    return new ResponseElement.Heartbeat();
                }
                Stored event = item.data();
                return new com.opencqrs.esdb.client.Event(event.source(), event.subject(), event.type(), event.data(), event.specversion(),
                        event.id(), event.time(), event.datacontenttype(), event.hash(), event.predecessorhash());
            } catch (JacksonException e) {
                throw new ClientException.MarshallingException(e);
            }
        }

        /** The stored events, read only when somebody asks: the command router does not. */
        @Override
        public List<com.opencqrs.esdb.client.Event> fromWriteEventsResponse(String answer) {
            return new java.util.AbstractList<>() {
                private List<com.opencqrs.esdb.client.Event> events;

                private List<com.opencqrs.esdb.client.Event> events() {
                    if (events == null) {
                        events = answer.lines().map(line -> fromReadOrObserveResponseLine(line))
                                .filter(com.opencqrs.esdb.client.Event.class::isInstance).map(com.opencqrs.esdb.client.Event.class::cast).toList();
                    }
                    return events;
                }

                @Override
                public com.opencqrs.esdb.client.Event get(int index) {
                    return events().get(index);
                }

                @Override
                public int size() {
                    return events().size();
                }
            };
        }
    }

    /**
     * The HTTP client of every store call, the framework's command client included (its builder bean): a request
     * that sets no timeout gets STALL_MS, so no call waits longer than that for the answer to begin.
     */
    public static HttpClient.Builder httpClient() {
        return new Bounded(HttpClient.newBuilder());
    }

    private record Bounded(HttpClient.Builder inner) implements HttpClient.Builder {
        @Override
        public HttpClient.Builder cookieHandler(java.net.CookieHandler handler) {
            inner.cookieHandler(handler);
            return this;
        }

        @Override
        public HttpClient.Builder connectTimeout(Duration duration) {
            inner.connectTimeout(duration);
            return this;
        }

        @Override
        public HttpClient.Builder sslContext(javax.net.ssl.SSLContext context) {
            inner.sslContext(context);
            return this;
        }

        @Override
        public HttpClient.Builder sslParameters(javax.net.ssl.SSLParameters parameters) {
            inner.sslParameters(parameters);
            return this;
        }

        @Override
        public HttpClient.Builder executor(java.util.concurrent.Executor executor) {
            inner.executor(executor);
            return this;
        }

        @Override
        public HttpClient.Builder followRedirects(HttpClient.Redirect policy) {
            inner.followRedirects(policy);
            return this;
        }

        @Override
        public HttpClient.Builder version(HttpClient.Version version) {
            inner.version(version);
            return this;
        }

        @Override
        public HttpClient.Builder priority(int priority) {
            inner.priority(priority);
            return this;
        }

        @Override
        public HttpClient.Builder proxy(java.net.ProxySelector selector) {
            inner.proxy(selector);
            return this;
        }

        @Override
        public HttpClient.Builder authenticator(java.net.Authenticator authenticator) {
            inner.authenticator(authenticator);
            return this;
        }

        @Override
        public HttpClient.Builder localAddress(java.net.InetAddress address) {
            inner.localAddress(address);
            return this;
        }

        @Override
        public HttpClient build() {
            return new Timed(inner.build());
        }
    }

    private static final String WRITE_EVENTS = "/api/v2/data/write-events";

    /** The paths the framework's client calls when it routes a command, and where they go: the class has those of v1 only. */
    static final Map<String, String> FRAMEWORK_PATHS =
            Map.of("/api/v1/write-events", WRITE_EVENTS, "/api/v1/read-events", "/api/v2/data/read-events");

    private static final class Timed extends HttpClient {
        private final HttpClient inner;

        Timed(HttpClient inner) {
            this.inner = inner;
        }

        private static HttpRequest bounded(HttpRequest request) {
            String path = request.uri().getPath();
            String moved = FRAMEWORK_PATHS.get(path);
            if (moved == null && path.startsWith("/api/v1/")) {
                throw new UnsupportedOperationException("the app speaks the v2 API of the store only, not " + path);
            }
            if (moved == null && request.timeout().isPresent()) {
                return request;
            }
            HttpRequest.Builder builder = HttpRequest.newBuilder(request, (name, value) -> true);
            if (moved != null) {
                builder.uri(request.uri().resolve(moved));
                if (!moved.equals(WRITE_EVENTS)) {
                    builder.method("QUERY", request.bodyPublisher().orElseThrow());
                }
            }
            if (request.timeout().isEmpty()) {
                builder.timeout(Duration.ofMillis(STALL_MS));
            }
            return builder.build();
        }

        @Override
        public java.util.Optional<java.net.CookieHandler> cookieHandler() {
            return inner.cookieHandler();
        }

        @Override
        public java.util.Optional<Duration> connectTimeout() {
            return inner.connectTimeout();
        }

        @Override
        public Redirect followRedirects() {
            return inner.followRedirects();
        }

        @Override
        public java.util.Optional<java.net.ProxySelector> proxy() {
            return inner.proxy();
        }

        @Override
        public javax.net.ssl.SSLContext sslContext() {
            return inner.sslContext();
        }

        @Override
        public javax.net.ssl.SSLParameters sslParameters() {
            return inner.sslParameters();
        }

        @Override
        public java.util.Optional<java.net.Authenticator> authenticator() {
            return inner.authenticator();
        }

        @Override
        public Version version() {
            return inner.version();
        }

        @Override
        public java.util.Optional<java.util.concurrent.Executor> executor() {
            return inner.executor();
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
                throws IOException, InterruptedException {
            HttpRequest sent = bounded(request);
            if (!sent.uri().getPath().equals(WRITE_EVENTS)) {
                // The app reads its own answers item by item as they come; the framework's client does not know an end.
                return inner.send(sent, FRAMEWORK_PATHS.containsKey(request.uri().getPath()) ? Whole.read(handler) : handler);
            }
            // Every append, the framework's and the port's, is one store write span; a refused one ends it with an error.
            byte[] body = bodyOf(sent);
            HttpRequest again = HttpRequest.newBuilder(sent, (name, value) -> true)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            try {
                return Telemetry.write(Telemetry.EVENTSOURCINGDB, eventSizes(body), () -> {
                    try {
                        return inner.send(again, Whole.written(handler));
                    } catch (IOException | InterruptedException e) {
                        throw new Checked(e);
                    }
                }, response -> response.statusCode() >= 300);
            } catch (Checked wrapped) {
                if (wrapped.getCause() instanceof InterruptedException interrupted) {
                    throw interrupted;
                }
                throw (IOException) wrapped.getCause();
            }
        }

        private static final class Checked extends RuntimeException {
            private static final long serialVersionUID = 1L;

            Checked(Exception cause) {
                super(cause);
            }
        }

        // The UTF-8 size of each event as the request carries it.
        private static List<Integer> eventSizes(byte[] body) {
            List<Integer> sizes = new ArrayList<>();
            try {
                tools.jackson.databind.JsonNode events = ITEMS.readTree(body).get("events");
                if (events != null) {
                    events.forEach(event -> sizes.add(ITEMS.writeValueAsBytes(event).length));
                }
            } catch (RuntimeException unreadable) {
                // not an append body the store would take: it is sent as it is and its answer tells
            }
            return sizes;
        }

        private static byte[] bodyOf(HttpRequest request) {
            HttpRequest.BodyPublisher publisher = request.bodyPublisher().orElse(null);
            if (publisher == null) {
                return new byte[0];
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            java.util.concurrent.CompletableFuture<Void> done = new java.util.concurrent.CompletableFuture<>();
            publisher.subscribe(new java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>() {
                @Override
                public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) {
                    subscription.request(Long.MAX_VALUE);
                }

                @Override
                public void onNext(java.nio.ByteBuffer item) {
                    byte[] bytes = new byte[item.remaining()];
                    item.get(bytes);
                    out.write(bytes, 0, bytes.length);
                }

                @Override
                public void onError(Throwable failure) {
                    done.completeExceptionally(failure);
                }

                @Override
                public void onComplete() {
                    done.complete(null);
                }
            });
            done.join();
            return out.toByteArray();
        }

        @Override
        public <T> java.util.concurrent.CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler) {
            return inner.sendAsync(bounded(request), handler);
        }

        @Override
        public <T> java.util.concurrent.CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> handler, HttpResponse.PushPromiseHandler<T> pushes) {
            return inner.sendAsync(bounded(request), handler, pushes);
        }

        @Override
        public void close() {
            inner.close();
        }
    }

    private static String text(Object body) {
        if (body instanceof InputStream stream) {
            try (stream) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "";
            }
        }
        return String.valueOf(body);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String line) {
        return json.readValue(line, Map.class);
    }

    static Subscription.Event event(Object payload) {
        return event(payload, 0);
    }

    @SuppressWarnings("unchecked")
    private static Subscription.Event event(Object payload, long bytes) {
        Map<String, Object> event = (Map<String, Object>) payload;
        Object data = event.get("data");
        Object time = event.get("time");
        return new Subscription.Event(
                String.valueOf(event.get("id")),
                String.valueOf(event.get("type")),
                String.valueOf(event.get("subject")),
                time == null ? null : Instant.parse(String.valueOf(time)),
                data instanceof Map<?, ?> map ? (Map<String, ?>) map : null,
                event.get("hash") instanceof String hash && !hash.isEmpty() ? hash : null,
                bytes);
    }
}
