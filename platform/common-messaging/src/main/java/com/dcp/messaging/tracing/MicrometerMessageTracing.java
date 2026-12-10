package com.dcp.messaging.tracing;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/** {@link MessageTracing} on Micrometer Tracing (the OpenTelemetry bridge in the services). */
public class MicrometerMessageTracing implements MessageTracing {

    private final Tracer tracer;
    private final Propagator propagator;

    public MicrometerMessageTracing(Tracer tracer, Propagator propagator) {
        this.tracer = tracer;
        this.propagator = propagator;
    }

    @Override
    public String currentTraceparent() {
        Span current = tracer.currentSpan();
        return current == null ? null : traceparent(current.context());
    }

    @Override
    public Producer startProducer(String parent, String name, Map<String, String> tags) {
        Span span = start(parent, name, Span.Kind.PRODUCER, tags);
        String traceparent = traceparent(span.context());
        return new Producer() {
            @Override
            public String traceparent() {
                return traceparent;
            }

            @Override
            public void outcome(String outcome) {
                span.tag("messaging.outcome", outcome);
            }

            @Override
            public void error(Throwable error) {
                span.error(error);
            }

            @Override
            public void end() {
                span.end();
            }
        };
    }

    @Override
    public <T> T consume(String parent, String name, Map<String, String> tags, Supplier<T> work,
                         Function<T, String> outcome) {
        Span span = start(parent, name, Span.Kind.CONSUMER, tags);
        try (Tracer.SpanInScope scope = tracer.withSpan(span)) {
            T result = work.get();
            String tag = outcome.apply(result);
            if (tag != null) {
                span.tag("messaging.outcome", tag);
            }
            return result;
        } catch (RuntimeException | Error e) {
            span.error(e);
            throw e;
        } finally {
            span.end();
        }
    }

    private Span start(String parent, String name, Span.Kind kind, Map<String, String> tags) {
        Map<String, String> carrier = new HashMap<>();
        if (parent != null && !parent.isBlank()) {
            carrier.put(TRACEPARENT, parent);
        }
        // An empty carrier yields a builder without a parent: a new trace.
        Span.Builder builder = propagator.extract(carrier, Map::get).name(name).kind(kind);
        tags.forEach(builder::tag);
        return builder.start();
    }

    private String traceparent(TraceContext context) {
        Map<String, String> carrier = new HashMap<>();
        propagator.inject(context, carrier, Map::put);
        return carrier.get(TRACEPARENT);
    }
}
