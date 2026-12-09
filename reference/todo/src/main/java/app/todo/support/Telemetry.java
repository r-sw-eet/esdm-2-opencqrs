package app.todo.support;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The family's telemetry contract (blueprint R3-5): one server span per HTTP request, one {@code router.route} span per
 * routed command or query, one store write span per append, and the router and store metrics. Nothing else is traced.
 */
public final class Telemetry {

    public static final long EXPORT_INTERVAL_MS = 10_000;
    public static final String COMMAND_ROUTER = "commandRouter";
    public static final String QUERY_ROUTER = "queryRouter";
    public static final String EVENTSOURCINGDB = "eventsourcingdb";
    public static final String POSTGRESQL = "postgresql";
    private static final String SCOPE = "opencqrs";

    private static final AttributeKey<String> ROUTER_NAME = AttributeKey.stringKey("router_name");
    private static final AttributeKey<String> MESSAGE_TYPE = AttributeKey.stringKey("message_type");
    private static final AttributeKey<String> STATUS = AttributeKey.stringKey("status");
    private static final AttributeKey<String> OPERATION = AttributeKey.stringKey("operation");
    private static final String WRITE_EVENTS = "writeEvents";

    private static final ThreadLocal<String> CORRELATION = new ThreadLocal<>();

    private record StoreMetrics(LongCounter operations, DoubleHistogram duration, DoubleHistogram eventSize) {}

    private record Instruments(Tracer tracer, LongCounter routed, DoubleHistogram routing, Map<String, StoreMetrics> stores) {

        static Instruments of(OpenTelemetry telemetry) {
            Meter meter = telemetry.getMeter(SCOPE);
            Map<String, StoreMetrics> stores = new java.util.HashMap<>();
            for (String store : List.of(EVENTSOURCINGDB, POSTGRESQL)) {
                stores.put(store, new StoreMetrics(
                        meter.counterBuilder(store + "_operation_total").build(),
                        meter.histogramBuilder(store + "_operation_duration_seconds").setUnit("s").build(),
                        meter.histogramBuilder(store + "_event_size_bytes").setUnit("By").build()));
            }
            return new Instruments(telemetry.getTracer(SCOPE), meter.counterBuilder("router_messages_routed_total").build(),
                    meter.histogramBuilder("router_routing_duration_seconds").setUnit("s").build(), Map.copyOf(stores));
        }
    }

    private static volatile Instruments current = Instruments.of(OpenTelemetry.noop());

    private Telemetry() {}

    /** Exports over OTLP/HTTP when OTEL_EXPORTER_OTLP_ENDPOINT is set; otherwise nothing is recorded anywhere. */
    public static void start(String appName) {
        String endpoint = System.getenv("OTEL_EXPORTER_OTLP_ENDPOINT");
        if (endpoint == null || endpoint.isBlank()) {
            return;
        }
        String base = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
        String service = System.getenv("OTEL_SERVICE_NAME");
        Resource resource = Resource.getDefault().merge(Resource.create(Attributes.of(AttributeKey.stringKey("service.name"),
                service == null || service.isBlank() ? appName : service)));
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder().setResource(resource)
                        .addSpanProcessor(BatchSpanProcessor.builder(
                                OtlpHttpSpanExporter.builder().setEndpoint(base + "/v1/traces").build()).build())
                        .build())
                .setMeterProvider(SdkMeterProvider.builder().setResource(resource)
                        .registerMetricReader(PeriodicMetricReader.builder(
                                        OtlpHttpMetricExporter.builder().setEndpoint(base + "/v1/metrics").build())
                                .setInterval(Duration.ofMillis(EXPORT_INTERVAL_MS)).build())
                        .build())
                .build();
        exporting = sdk;
        install(sdk);
    }

    private static volatile OpenTelemetrySdk exporting;

    /** Sends what is still held; a receiver that does not answer holds up no stop. */
    public static void stop() {
        OpenTelemetrySdk sdk = exporting;
        if (sdk != null) {
            sdk.shutdown().join(2, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    /** Records through this provider from now on (the exporting SDK, or a test's in-memory one). */
    public static void install(OpenTelemetry telemetry) {
        current = Instruments.of(telemetry);
    }

    // ---- HTTP --------------------------------------------------------------------------------------

    /** Opens the server span of one request; the correlation id stays readable on this thread until {@link #served}. */
    /** The span never holds the query: it is what people searched for. */
    public static Span serve(String method, String path, String correlationId) {
        CORRELATION.set(correlationId);
        return current.tracer().spanBuilder("HTTP " + method + " " + path).setSpanKind(SpanKind.SERVER)
                .setAttribute("http.method", method).setAttribute("url.path", path).setAttribute("http.target", path)
                .setAttribute("correlation_id", correlationId).startSpan();
    }

    public static void served(Span span, int status, Throwable failure) {
        CORRELATION.remove();
        span.setAttribute("http.status_code", (long) status);
        if (status >= 400 || failure != null) {
            span.setStatus(StatusCode.ERROR);
        }
        span.end();
    }

    /** The correlation id of the request this thread serves, or null outside a request. */
    public static String correlationId() {
        return CORRELATION.get();
    }

    // ---- the routers -------------------------------------------------------------------------------

    /** One routed command. */
    public static <T> T route(String type, Map<String, ?> meta, Supplier<T> call) {
        return route(COMMAND_ROUTER, type, String.valueOf(meta.get(Write.CORRELATION)), call, answer -> false);
    }

    /** One routed command or query; a thrown error, or an answer {@code refused} names, is a routing error. */
    public static <T> T route(String router, String type, String correlationId, Supplier<T> call, Predicate<T> refused) {
        Instruments in = current;
        String messageType = type == null ? "unknown" : type;
        Span span = in.tracer().spanBuilder("router.route").setSpanKind(SpanKind.INTERNAL)
                .setAttribute("messaging.system", "nimbusRouter").setAttribute("messaging.router_name", router)
                .setAttribute("messaging.operation", "route").setAttribute("messaging.destination", messageType)
                .setAttribute("correlation_id", correlationId == null ? "" : correlationId).startSpan();
        long start = System.nanoTime();
        boolean failed = true;
        Scope scope = span.makeCurrent();
        try {
            T answer = call.get();
            failed = refused.test(answer);
            return answer;
        } finally {
            scope.close();
            if (failed) {
                span.setStatus(StatusCode.ERROR);
            }
            span.end();
            in.routed().add(1, Attributes.of(ROUTER_NAME, router, MESSAGE_TYPE, messageType, STATUS, failed ? "error" : "success"));
            in.routing().record(seconds(start), Attributes.of(ROUTER_NAME, router, MESSAGE_TYPE, messageType));
        }
    }

    // ---- the event store ---------------------------------------------------------------------------

    /** One append call: its span, its count and duration, and one size record per event as the app serialized it. */
    public static <T> T write(String store, List<Integer> eventSizes, Supplier<T> call, Predicate<T> failedAnswer) {
        Instruments in = current;
        StoreMetrics metrics = in.stores().get(store);
        Span span = in.tracer().spanBuilder(store + "." + WRITE_EVENTS).setSpanKind(SpanKind.CLIENT)
                .setAttribute("db.system", store).setAttribute("db.operation", WRITE_EVENTS).startSpan();
        eventSizes.forEach(size -> metrics.eventSize().record(size));
        long start = System.nanoTime();
        boolean failed = true;
        Scope scope = span.makeCurrent();
        try {
            T answer = call.get();
            failed = failedAnswer.test(answer);
            return answer;
        } finally {
            scope.close();
            if (failed) {
                span.setStatus(StatusCode.ERROR);
            }
            span.end();
            metrics.operations().add(1, Attributes.of(OPERATION, WRITE_EVENTS, STATUS, failed ? "error" : "success"));
            metrics.duration().record(seconds(start), Attributes.of(OPERATION, WRITE_EVENTS));
        }
    }

    private static double seconds(long startNanos) {
        return (System.nanoTime() - startNanos) / 1e9;
    }
}
