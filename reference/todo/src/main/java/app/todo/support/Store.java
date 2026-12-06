package app.todo.support;

import java.io.BufferedReader;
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
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.ObjectMapper;

/**
 * The event store port on EventSourcingDB: the only class besides the framework's command router that talks
 * to the store. Reads, the feed, boundary queries and the probe go over the store's HTTP API.
 */
public final class Store {

    /** Silence this long ends any call as an outage: no answer begun, or no line on an open answer (heartbeats come every second). */
    public static final long STALL_MS = 10_000;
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

    /** The store refused a request; its status and its answer, as the store wrote it. */
    public static final class Rejected extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final int status;
        private final String body;

        public Rejected(int status, String body) {
            super(status + " " + body);
            this.status = status;
            this.body = body;
        }

        public int status() {
            return status;
        }

        public String body() {
            return body;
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

    /** No answer came, or the answer broke off: an outage, whatever name the transport gave its IOException. */
    public static final class Unreachable extends UncheckedIOException {
        private static final long serialVersionUID = 1L;

        public Unreachable(String message, IOException cause) {
            super(message, cause);
        }
    }

    // A garbled answer or a TLS refusal is not an outage: it counts like any failure the store did not explain.
    private static UncheckedIOException broken(String message, IOException failure) {
        return refused(failure) ? new UncheckedIOException(message, failure) : new Unreachable(message, failure);
    }

    // Malformed HTTP, or TLS that refused to start; a peer closing an established TLS connection is a close (R6-7).
    static boolean refused(IOException failure) {
        for (Throwable cause = failure; cause != null; cause = Failure.next(cause)) {
            if (cause instanceof java.net.ProtocolException || cause instanceof javax.net.ssl.SSLHandshakeException
                    || cause instanceof javax.net.ssl.SSLPeerUnverifiedException || cause instanceof javax.net.ssl.SSLProtocolException
                    || cause instanceof javax.net.ssl.SSLKeyException || cause instanceof java.security.cert.CertificateException) {
                return true;
            }
        }
        return false;
    }

    /** One equality selector of a boundary: an event type and the payload fields it must carry. */
    public record Clause(String type, Map<String, Object> fields) {}

    /** An open feed: {@code next} blocks for the next event, null once closed. */
    public interface Feed {
        Subscription.Event next() throws InterruptedException;

        void close();
    }

    // ---- the store's own answer ----------------------------------------------------------------

    // The category EventSourcingDB puts before the colon of a refused request: "state conflict", "schema conflict".
    private static final Pattern CATEGORY = Pattern.compile("^([a-z][a-z ]*[a-z]):");
    // How the framework's client renders the store's answer inside its exception.
    private static final Pattern CLIENT_ANSWER = Pattern.compile("error=([^\\]]*)");

    /**
     * What the store's answer says about a failure, or null when it says nothing. A 409 is a lost race only
     * when the store calls it a state conflict; a schema conflict is the store refusing the data, which no
     * retry gets past. Credentials it does not take are a configuration error.
     */
    public static Failure.Kind classify(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = Failure.next(cause)) {
            if (cause instanceof Unreachable) {
                return Failure.Kind.TRANSIENT;
            }
            Integer status = null;
            String answer = null;
            if (cause instanceof Rejected rejected) {
                status = rejected.status();
                answer = rejected.body();
            } else if (cause instanceof com.opencqrs.esdb.client.ClientException.HttpException http) {
                status = http.getStatusCode();
                Matcher rendered = CLIENT_ANSWER.matcher(String.valueOf(http.getMessage()));
                answer = rendered.find() ? rendered.group(1) : String.valueOf(http.getMessage());
            }
            if (status == null) {
                continue;
            }
            if (status == 401 || status == 403) {
                return Failure.Kind.FATAL;
            }
            if (status == 429 || status >= 500) {
                return Failure.Kind.TRANSIENT;
            }
            if (status == 409) {
                return "state conflict".equals(category(answer)) ? Failure.Kind.TRANSIENT : Failure.Kind.FATAL;
            }
            return null;
        }
        return null;
    }

    /** The category of a refused request, the words before its first colon. */
    static String category(String answer) {
        Matcher matcher = CATEGORY.matcher(answer == null ? "" : answer.strip());
        return matcher.find() ? matcher.group(1) : "";
    }

    /** True for a lost race only: the store answered 409 with a state conflict. */
    public static boolean lostRace(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = Failure.next(cause)) {
            if (cause.getClass().getSimpleName().equals("ConcurrencyException")
                    || (cause instanceof Rejected rejected && rejected.status() == 409)) {
                return classify(failure) == Failure.Kind.TRANSIENT;
            }
        }
        return false;
    }

    /** Credentials the store does not take, or a host name that does not resolve at boot. */
    public static boolean misconfigured(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = Failure.next(cause)) {
            if (cause instanceof Rejected rejected && (rejected.status() == 401 || rejected.status() == 403)) {
                return true;
            }
            if (cause instanceof com.opencqrs.esdb.client.ClientException.HttpException http
                    && (http.getStatusCode() == 401 || http.getStatusCode() == 403)) {
                return true;
            }
            if (cause instanceof java.net.UnknownHostException || cause instanceof NotAnEventStore) {
                return true;
            }
        }
        return false;
    }

    // ---- the port -------------------------------------------------------------------------------

    /** Every event of one subject, oldest first. */
    public List<Subscription.Event> load(String subject) {
        List<Subscription.Event> events = new ArrayList<>();
        lines("read-events", Map.of("subject", subject, "options", Map.of("recursive", false)), line -> {
            if ("event".equals(line.get("type"))) {
                events.add(event(line.get("payload")));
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
        request("write-events", body, HttpResponse.BodyHandlers.ofString());
    }

    /** The feed of every event after {@code after} (all of them for null), followed live. */
    public Feed observe(Long after) {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("recursive", true);
        if (after != null) {
            options.put("lowerBound", Map.of("id", String.valueOf(after), "type", "exclusive"));
        }
        HttpResponse<InputStream> response = request("observe-events", Map.of("subject", "/", "options", options),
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
                        if (refused(e)) {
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
                    Map<String, Object> line = parse(text);
                    switch (String.valueOf(line.get("type"))) {
                        case "event" -> {
                            return event(line.get("payload"));
                        }
                        case "error" -> throw new Closed("the store ended the stream: " + line.get("payload"));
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
        lines("read-events",
                Map.of("subject", "/", "options", Map.of("recursive", true, "order", "antichronological")),
                line -> {
                    if ("event".equals(line.get("type"))) {
                        newest[0] = event(line.get("payload")).position();
                        return false;
                    }
                    return true;
                });
        return newest[0];
    }

    /** The events any of the clauses selects, oldest first. */
    public List<Subscription.Event> query(List<Clause> clauses) {
        List<Subscription.Event> events = new ArrayList<>();
        if (clauses.isEmpty()) {
            return events;
        }
        String query = "FROM e IN events WHERE " + selector(clauses) + " PROJECT INTO e";
        lines("run-eventql-query", Map.of("query", query), line -> {
            if ("row".equals(line.get("type"))) {
                events.add(event(line.get("payload")));
            } else if ("error".equals(line.get("type"))) {
                throw new Rejected(400, String.valueOf(line.get("payload")));
            }
            return true;
        });
        events.sort(java.util.Comparator.comparingLong(Subscription.Event::position));
        return events;
    }

    /** The store's EventQL for the clauses; a value it could not quote safely is left out, which only widens it. */
    public static String selector(List<Clause> clauses) {
        List<String> any = new ArrayList<>();
        for (Clause clause : clauses) {
            List<String> all = new ArrayList<>();
            all.add("e.type == " + literal(clause.type()));
            clause.fields().forEach((field, value) -> {
                String quoted = literal(value);
                if (quoted != null && field.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                    all.add("e.data.payload." + field + " == " + quoted);
                }
            });
            any.add("(" + String.join(" AND ", all) + ")");
        }
        return "(" + String.join(" OR ", any) + ")";
    }

    // A value that cannot be quoted safely is never spliced into a query.
    static String literal(Object value) {
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        if (value instanceof String text && !text.matches("(?s).*[\"\\\\\\p{Cntrl}].*")) {
            return "\"" + text + "\"";
        }
        return null;
    }

    /** What EventSourcingDB answers a token it takes; every client SDK's verifyApiToken reads the same. */
    static final String TOKEN_VERIFIED = "io.eventsourcingdb.api.api-token-verified";

    /** A server that answered the probe, but not as EventSourcingDB does: the URL names something else. */
    public static final class NotAnEventStore extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public NotAnEventStore(String message) {
            super(message);
        }
    }

    /** An authenticated call: the store must take the token and answer as EventSourcingDB, its body read under STALL_MS. */
    public boolean probe() {
        HttpResponse<InputStream> response = request("verify-api-token", Map.of(), HttpResponse.BodyHandlers.ofInputStream());
        StringBuilder answer = new StringBuilder();
        try (Silence reader = new Silence(response.body())) {
            String text;
            while ((text = reader.readLine()) != null) {
                answer.append(text);
            }
            if (reader.stalled()) {
                throw new UncheckedIOException(new java.net.http.HttpTimeoutException(
                        "the store sent nothing for " + STALL_MS / 1_000 + " s (verify-api-token)"));
            }
        } catch (IOException e) {
            throw broken("failed to read verify-api-token", e);
        }
        Object type = null;
        try {
            if (json.readValue(answer.toString(), Object.class) instanceof Map<?, ?> verified) {
                type = verified.get("type");
            }
        } catch (RuntimeException notJson) {
            // a body that is no JSON is no store's answer
        }
        if (!TOKEN_VERIFIED.equals(type)) {
            throw new NotAnEventStore("not an EventSourcingDB: " + base + " answered the token check without " + TOKEN_VERIFIED);
        }
        return true;
    }

    /** The newest {@code count} events, newest first. */
    public List<Subscription.Event> recent(int count) {
        List<Subscription.Event> events = new ArrayList<>();
        lines("read-events",
                Map.of("subject", "/", "options", Map.of("recursive", true, "order", "antichronological")),
                line -> {
                    if ("event".equals(line.get("type"))) {
                        events.add(event(line.get("payload")));
                    }
                    return events.size() < count;
                });
        return events;
    }

    /** EventSourcingDB keeps its own layout: nothing to create. */
    public void prepare() {}

    /** True when this store refused a subject it cannot hold, on any call of this port. */
    public static boolean malformedSubject(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = Failure.next(cause)) {
            if (cause instanceof Rejected rejected && rejected.status() == 400
                    && String.valueOf(rejected.body()).contains("subject is malformed")) {
                return true;
            }
        }
        return false;
    }

    /** EventSourcingDB keeps no per-subject sequence, so an event has no playhead here. */
    public Long playhead(String id) {
        return null;
    }

    // ---- HTTP -----------------------------------------------------------------------------------

    private interface Line {
        boolean take(Map<String, Object> line);
    }

    private void lines(String endpoint, Object body, Line each) {
        HttpResponse<InputStream> response = request(endpoint, body, HttpResponse.BodyHandlers.ofInputStream());
        try (Silence reader = new Silence(response.body())) {
            String text;
            while ((text = reader.readLine()) != null) {
                if (!text.isBlank() && !each.take(parse(text))) {
                    return;
                }
            }
            if (reader.stalled()) {
                throw new UncheckedIOException(new java.net.http.HttpTimeoutException(
                        "the store sent nothing for " + STALL_MS / 1_000 + " s (" + endpoint + ")"));
            }
        } catch (IOException e) {
            throw broken("failed to read " + endpoint, e);
        }
    }

    private <T> HttpResponse<T> request(String endpoint, Object body, HttpResponse.BodyHandler<T> handler) {
        HttpRequest request = HttpRequest.newBuilder(base.resolve("/api/v1/" + endpoint))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
        HttpResponse<T> response;
        try {
            response = http.send(request, handler);
        } catch (IOException e) {
            throw broken("the store is out of reach (" + endpoint + ")", e);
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

    private static final class Timed extends HttpClient {
        private final HttpClient inner;

        Timed(HttpClient inner) {
            this.inner = inner;
        }

        private static HttpRequest bounded(HttpRequest request) {
            return request.timeout().isPresent() ? request
                    : HttpRequest.newBuilder(request, (name, value) -> true).timeout(Duration.ofMillis(STALL_MS)).build();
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
            if (!request.uri().getPath().endsWith("/api/v1/write-events")) {
                return inner.send(bounded(request), handler);
            }
            // Every append, the framework's and the port's, is one store write span.
            byte[] body = bodyOf(request);
            HttpRequest again = HttpRequest.newBuilder(bounded(request), (name, value) -> true)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            try {
                return Telemetry.write(Telemetry.EVENTSOURCINGDB, eventSizes(body), () -> {
                    try {
                        return inner.send(again, handler);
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

        private static final tools.jackson.databind.json.JsonMapper SIZES = tools.jackson.databind.json.JsonMapper.builder().build();

        // The UTF-8 size of each event as the request carries it.
        private static List<Integer> eventSizes(byte[] body) {
            List<Integer> sizes = new ArrayList<>();
            try {
                tools.jackson.databind.JsonNode events = SIZES.readTree(body).get("events");
                if (events != null) {
                    events.forEach(event -> sizes.add(SIZES.writeValueAsBytes(event).length));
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

    @SuppressWarnings("unchecked")
    private static Subscription.Event event(Object payload) {
        Map<String, Object> event = (Map<String, Object>) payload;
        Object data = event.get("data");
        Object time = event.get("time");
        return new Subscription.Event(
                String.valueOf(event.get("id")),
                String.valueOf(event.get("type")),
                String.valueOf(event.get("subject")),
                time == null ? null : Instant.parse(String.valueOf(time)),
                data instanceof Map<?, ?> map ? (Map<String, ?>) map : null);
    }
}
