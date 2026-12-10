package com.dcp.messaging.outbox;

import com.dcp.messaging.tracing.MessageTracing;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.amqp.AmqpAuthenticationException;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/**
 * Publishes claimed rows with publisher confirms and the mandatory flag (PROJECT_SPEC.md §7.3),
 * outside any database transaction. Messages of one batch are pipelined: all are sent, then all
 * confirms are awaited against one deadline. Each message's producer span stays open until its
 * outcome is known, so a negative, missing or interrupted confirm is recorded on the span as an error
 * (ADR-0010 §2).
 */
public class OutboxPublisher {

    private final RabbitTemplate rabbit;
    private final Duration confirmTimeout;
    private final MessageTracing tracing;

    public OutboxPublisher(RabbitTemplate rabbit, Duration confirmTimeout) {
        this(rabbit, confirmTimeout, MessageTracing.NONE);
    }

    public OutboxPublisher(RabbitTemplate rabbit, Duration confirmTimeout, MessageTracing tracing) {
        if (!rabbit.getConnectionFactory().isPublisherConfirms()
                || !rabbit.getConnectionFactory().isPublisherReturns()) {
            throw new IllegalStateException("The outbox needs a connection factory with correlated publisher "
                    + "confirms and returns (spring.rabbitmq.publisher-confirm-type=correlated, "
                    + "spring.rabbitmq.publisher-returns=true)");
        }
        rabbit.setMandatory(true);
        this.rabbit = rabbit;
        this.confirmTimeout = confirmTimeout;
        this.tracing = tracing;
    }

    public List<PublishOutcome> publish(List<ClaimedMessage> messages) {
        List<CorrelationData> pending = new ArrayList<>(messages.size());
        List<PublishOutcome> outcomes = new ArrayList<>(messages.size());
        List<MessageTracing.Producer> spans = new ArrayList<>(messages.size());
        List<AmqpException> sendErrors = new ArrayList<>(messages.size());
        try {
            send(messages, pending, outcomes, spans, sendErrors);
            long deadline = System.nanoTime() + confirmTimeout.toNanos();
            for (int i = 0; i < messages.size(); i++) {
                CorrelationData correlation = pending.get(i);
                if (correlation != null) {
                    outcomes.set(i, await(correlation, deadline));
                }
                record(spans.get(i), outcomes.get(i), sendErrors.get(i));
            }
            return outcomes;
        } finally {
            spans.forEach(MessageTracing.Producer::end);
        }
    }

    private void send(List<ClaimedMessage> messages, List<CorrelationData> pending, List<PublishOutcome> outcomes,
                      List<MessageTracing.Producer> spans, List<AmqpException> sendErrors) {
        for (ClaimedMessage message : messages) {
            CorrelationData correlation = new CorrelationData(message.id().toString());
            Object stored = message.headers().get(MessageTracing.TRACEPARENT);
            MessageTracing.Producer span = tracing.startProducer(stored == null ? null : stored.toString(),
                    "publish " + message.routingKey(), Map.of("messaging.system", "rabbitmq",
                            "messaging.destination.name", message.exchange(),
                            "messaging.rabbitmq.destination.routing_key", message.routingKey(),
                            "messaging.message.type", message.messageType()));
            spans.add(span);
            try {
                rabbit.send(message.exchange(), message.routingKey(), toAmqp(message, span.traceparent()),
                        correlation);
                pending.add(correlation);
                outcomes.add(null);
                sendErrors.add(null);
            } catch (AmqpConnectException | AmqpAuthenticationException e) {
                // Refused before anything reached the broker.
                sendErrors.add(e);
                pending.add(null);
                outcomes.add(new PublishOutcome.Failed("not sent: " + rootMessage(e)));
            } catch (AmqpException e) {
                sendErrors.add(e);
                pending.add(null);
                outcomes.add(new PublishOutcome.Ambiguous("send interrupted: " + rootMessage(e)));
            }
        }
    }

    /**
     * Tags the outcome. Anything but a routed publish is the span's error: the send exception when
     * sending failed, otherwise the confirm-stage reason (nack, return, timeout, interruption).
     */
    private static void record(MessageTracing.Producer span, PublishOutcome outcome, AmqpException sendError) {
        String reason = switch (outcome) {
            case PublishOutcome.Routed routed -> null;
            case PublishOutcome.Unroutable unroutable -> "unroutable: " + unroutable.reason();
            case PublishOutcome.Failed failed -> failed.reason();
            case PublishOutcome.Ambiguous ambiguous -> ambiguous.reason();
        };
        span.outcome(switch (outcome) {
            case PublishOutcome.Routed routed -> "routed";
            case PublishOutcome.Unroutable unroutable -> "unroutable";
            case PublishOutcome.Failed failed -> "failed";
            case PublishOutcome.Ambiguous ambiguous -> "ambiguous";
        });
        if (sendError != null) {
            span.error(sendError);
        } else if (reason != null) {
            span.error(new PublishFailure(reason));
        }
    }

    /** The broker's answer to a publish, recorded on the producer span; never thrown. */
    static final class PublishFailure extends RuntimeException {

        PublishFailure(String message) {
            super(message, null, false, false);
        }
    }

    private static PublishOutcome await(CorrelationData correlation, long deadline) {
        CompletableFuture<CorrelationData.Confirm> future = correlation.getFuture();
        try {
            CorrelationData.Confirm confirm = future.get(Math.max(0, deadline - System.nanoTime()),
                    TimeUnit.NANOSECONDS);
            if (confirm.ack()) {
                ReturnedMessage returned = correlation.getReturned();
                return returned == null ? new PublishOutcome.Routed()
                        : new PublishOutcome.Unroutable(returned.getReplyCode() + " " + returned.getReplyText());
            }
            String reason = confirm.reason() == null ? "negative confirm" : confirm.reason();
            String lower = reason.toLowerCase(Locale.ROOT);
            // Spring AMQP nacks pending confirms when the channel closes: the broker may have taken them.
            if (lower.contains("closed") || lower.contains("shutdown")) {
                return new PublishOutcome.Ambiguous(reason);
            }
            return new PublishOutcome.Failed("nack: " + reason);
        } catch (TimeoutException e) {
            return new PublishOutcome.Ambiguous("no confirm within the timeout");
        } catch (ExecutionException e) {
            return new PublishOutcome.Ambiguous(rootMessage(e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new PublishOutcome.Ambiguous("interrupted while awaiting confirm");
        }
    }

    private static Message toAmqp(ClaimedMessage message, String traceparent) {
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding("UTF-8");
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        properties.setMessageId(String.valueOf(message.headers().get("messageId")));
        properties.setType(message.messageType());
        Object correlationId = message.headers().get("correlationId");
        if (correlationId != null) {
            properties.setCorrelationId(correlationId.toString());
        }
        for (Map.Entry<String, Object> header : message.headers().entrySet()) {
            properties.setHeader(header.getKey(), header.getValue());
        }
        if (traceparent != null) {
            // The producer span's context; the stored one (the writer's) is its parent.
            properties.setHeader(MessageTracing.TRACEPARENT, traceparent);
        }
        return new Message(message.body(), properties);
    }

    private static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + (root.getMessage() == null ? "" : ": " + root.getMessage());
    }
}
