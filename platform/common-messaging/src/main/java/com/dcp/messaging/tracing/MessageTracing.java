package com.dcp.messaging.tracing;

import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * W3C trace context across the outbox and the broker (PROJECT_SPEC.md §10, ADR-0010). The outbox
 * stores the {@code traceparent} of the span that wrote a message; the relay publishes it under a
 * producer span that continues that context; the inbox runs each delivery in a consumer span that
 * continues the producer's. Messages written by a handler therefore stay in the same trace, so one
 * trace follows an order from the gateway through every saga participant.
 *
 * <p>{@link #NONE} is used when no tracer is configured: nothing is recorded or propagated.
 */
public interface MessageTracing {

    /** The W3C {@code traceparent} header name, as stored in outbox headers and sent on AMQP. */
    String TRACEPARENT = "traceparent";

    MessageTracing NONE = new MessageTracing() {
        @Override
        public String currentTraceparent() {
            return null;
        }

        @Override
        public Producer startProducer(String parent, String name, Map<String, String> tags) {
            return Producer.NONE;
        }

        @Override
        public <T> T consume(String parent, String name, Map<String, String> tags, Supplier<T> work,
                             Function<T, String> outcome) {
            return work.get();
        }
    };

    /** The {@code traceparent} of the current span, or {@code null} when there is none. */
    String currentTraceparent();

    /** Starts a producer span continuing {@code parent} (may be {@code null}: a new trace). */
    Producer startProducer(String parent, String name, Map<String, String> tags);

    /**
     * Runs {@code work} in a consumer span continuing {@code parent}, tagging the span with the
     * outcome of its result ({@code messaging.outcome}) and recording any exception.
     */
    <T> T consume(String parent, String name, Map<String, String> tags, Supplier<T> work,
                  Function<T, String> outcome);

    /**
     * A started producer span: send {@link #traceparent()}, record the broker's answer with
     * {@link #outcome(String)} (and {@link #error(Throwable)} when it is not a success), then
     * {@link #end()}.
     */
    interface Producer {

        Producer NONE = new Producer() {
            @Override
            public String traceparent() {
                return null;
            }

            @Override
            public void outcome(String outcome) {
            }

            @Override
            public void error(Throwable error) {
            }

            @Override
            public void end() {
            }
        };

        /** The context to send with the message, or {@code null}. */
        String traceparent();

        /** Tags the span with {@code messaging.outcome}, the publish outcome once it is known. */
        void outcome(String outcome);

        void error(Throwable error);

        void end();
    }
}
