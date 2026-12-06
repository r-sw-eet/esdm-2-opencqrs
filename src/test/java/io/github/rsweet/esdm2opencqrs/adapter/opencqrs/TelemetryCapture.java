package io.github.rsweet.esdm2opencqrs.adapter.opencqrs;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.HistogramPointData;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.metrics.data.PointData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** An SDK with in-memory exporters, installed into an emitted app's Telemetry, read back as plain maps. */
final class TelemetryCapture implements AutoCloseable {

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final InMemoryMetricReader metrics = InMemoryMetricReader.create();
    private final OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spans)).build())
            .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(metrics).build())
            .build();
    private final InMemoryJava app;
    private final String telemetry;

    TelemetryCapture(InMemoryJava app, String telemetry) {
        this.app = app;
        this.telemetry = telemetry;
        app.call(telemetry, "install", (OpenTelemetry) sdk);
    }

    List<SpanData> finished() {
        return spans.getFinishedSpanItems();
    }

    /** The finished spans of one name, in end order: kind, status and attributes. */
    List<Map<String, Object>> spans(String name) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (SpanData span : finished()) {
            if (span.getName().equals(name)) {
                Map<String, Object> attributes = new TreeMap<>();
                span.getAttributes().forEach((key, value) -> attributes.put(key.getKey(), value));
                Map<String, Object> shown = new LinkedHashMap<>();
                shown.put("kind", span.getKind().name());
                shown.put("status", span.getStatus().getStatusCode().name());
                shown.put("attributes", attributes);
                out.add(shown);
            }
        }
        return out;
    }

    /** Every metric by name: its unit and its points (labels, and the count of a histogram or a counter's value). */
    Map<String, Map<String, Object>> metrics() {
        Map<String, Map<String, Object>> out = new TreeMap<>();
        for (MetricData metric : metrics.collectAllMetrics()) {
            List<Map<String, Object>> points = new ArrayList<>();
            for (PointData point : metric.getData().getPoints()) {
                Map<String, Object> labels = new TreeMap<>();
                point.getAttributes().forEach((key, value) -> labels.put(key.getKey(), value));
                Object value = point instanceof LongPointData counted ? (Object) counted.getValue()
                        : point instanceof HistogramPointData histogram ? (Object) ("n=" + histogram.getCount()) : point.toString();
                Map<String, Object> shown = new LinkedHashMap<>();
                shown.put("labels", labels);
                shown.put("value", value);
                points.add(shown);
            }
            points.sort(Comparator.comparing(Object::toString));
            Map<String, Object> shown = new LinkedHashMap<>();
            shown.put("unit", metric.getUnit());
            shown.put("points", points);
            out.put(metric.getName(), shown);
        }
        return out;
    }

    @Override
    public void close() {
        app.call(telemetry, "install", OpenTelemetry.noop());
        sdk.close();
    }
}
