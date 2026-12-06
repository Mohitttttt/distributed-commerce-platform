package com.dcp.messaging.outbox;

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
 * confirms are awaited against one deadline.
 */
public class OutboxPublisher {

    private final RabbitTemplate rabbit;
    private final Duration confirmTimeout;

    public OutboxPublisher(RabbitTemplate rabbit, Duration confirmTimeout) {
        if (!rabbit.getConnectionFactory().isPublisherConfirms()
                || !rabbit.getConnectionFactory().isPublisherReturns()) {
            throw new IllegalStateException("The outbox needs a connection factory with correlated publisher "
                    + "confirms and returns (spring.rabbitmq.publisher-confirm-type=correlated, "
                    + "spring.rabbitmq.publisher-returns=true)");
        }
        rabbit.setMandatory(true);
        this.rabbit = rabbit;
        this.confirmTimeout = confirmTimeout;
    }

    public List<PublishOutcome> publish(List<ClaimedMessage> messages) {
        List<CorrelationData> pending = new ArrayList<>(messages.size());
        List<PublishOutcome> outcomes = new ArrayList<>(messages.size());
        for (ClaimedMessage message : messages) {
            CorrelationData correlation = new CorrelationData(message.id().toString());
            try {
                rabbit.send(message.exchange(), message.routingKey(), toAmqp(message), correlation);
                pending.add(correlation);
                outcomes.add(null);
            } catch (AmqpConnectException | AmqpAuthenticationException e) {
                // Refused before anything reached the broker.
                pending.add(null);
                outcomes.add(new PublishOutcome.Failed("not sent: " + rootMessage(e)));
            } catch (AmqpException e) {
                pending.add(null);
                outcomes.add(new PublishOutcome.Ambiguous("send interrupted: " + rootMessage(e)));
            }
        }
        long deadline = System.nanoTime() + confirmTimeout.toNanos();
        for (int i = 0; i < messages.size(); i++) {
            CorrelationData correlation = pending.get(i);
            if (correlation != null) {
                outcomes.set(i, await(correlation, deadline));
            }
        }
        return outcomes;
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

    private static Message toAmqp(ClaimedMessage message) {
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
