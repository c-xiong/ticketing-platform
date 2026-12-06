package com.ticketing.common.messaging;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;

/**
 * Carries a trace across the outbox table. A message written to the outbox is published later, by
 * another thread, often by another instance, so the request's trace context isn't around anymore.
 * Kafka's own instrumentation would start a new trace there, and the request and its consequences
 * would show up as unrelated traces.
 *
 * Instead the W3C {@code traceparent} of the span that wrote the row is stored with it, and the
 * relay publishes the row inside a span whose parent is that context. In the tracing UI, the
 * request, the publish and every consumer downstream are one trace.
 */
public class OutboxTracing {

    static final String TRACEPARENT = "traceparent";

    private final Tracer tracer;
    private final Propagator propagator;

    public OutboxTracing(Tracer tracer, Propagator propagator) {
        this.tracer = tracer;
        this.propagator = propagator;
    }

    /** No tracing on the classpath, or none configured: store nothing, publish as before. */
    public static OutboxTracing none() {
        return new OutboxTracing(Tracer.NOOP, Propagator.NOOP);
    }

    /** @return the current span's traceparent header value, or null outside a (sampled) span */
    public String currentTraceParent() {
        Span span = tracer.currentSpan();
        if (span == null || span.isNoop()) {
            return null;
        }
        Map<String, String> carrier = new HashMap<>();
        propagator.inject(span.context(), carrier, (c, key, value) -> c.put(key, value));
        return carrier.get(TRACEPARENT);
    }

    /** Runs work inside a new span that continues the stored trace (or directly, if there is none). */
    public <T> T inTrace(String traceParent, String spanName, Supplier<T> work) {
        if (traceParent == null || traceParent.isBlank()) {
            return work.get();
        }
        Span span = propagator.extract(Map.of(TRACEPARENT, traceParent), (c, key) -> c.get(key))
                .name(spanName)
                .kind(Span.Kind.PRODUCER)
                .start();
        try (Tracer.SpanInScope scope = tracer.withSpan(span)) {
            return work.get();
        } finally {
            span.end();
        }
    }
}
