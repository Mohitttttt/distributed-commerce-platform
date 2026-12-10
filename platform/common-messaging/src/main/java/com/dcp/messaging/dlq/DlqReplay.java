package com.dcp.messaging.dlq;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;

/**
 * Operator tool that moves parked messages from {@code <queue>.dlq} back to where they were first
 * published (PROJECT_SPEC.md §7.4, F22, R8; runbook docs/runbooks/dlq-replay.md).
 *
 * <p>For each message, at most the DLQ depth seen at the start: take it with manual
 * acknowledgement, read the original exchange and routing key from the {@code x-death} record of
 * {@code <queue>}, republish the unchanged body and properties there (death headers removed) with
 * the mandatory flag and publisher confirms, and acknowledge the DLQ copy only once the broker has
 * confirmed <em>and routed</em> it. A message without a recoverable origin, a dry run, or a publish
 * that is not confirmed or not routed leaves the message in the DLQ: it is requeued there
 * explicitly, which a DLQ's unlimited delivery limit allows.
 *
 * <p>At least once, like dead-lettering itself: a crash between confirm and acknowledgement leaves a
 * copy in both places, and consumers deduplicate by {@code messageId} (§8.2). It must run as the
 * broker administrator: no application user may read a DLQ (§7.1).
 *
 * <pre>
 *   RABBITMQ_HOST=localhost RABBITMQ_ADMIN_USER=... RABBITMQ_ADMIN_PASSWORD=... \
 *   java -cp ... com.dcp.messaging.dlq.DlqReplay inventory.commands.q [--max N] [--dry-run]
 * </pre>
 * Exit status 0 when every message taken was replayed (or listed, for a dry run), 1 when any was
 * kept, 2 on a usage or connection error.
 */
public final class DlqReplay {

    static final Set<String> DEATH_HEADERS = Set.of("x-death", "x-first-death-exchange", "x-first-death-queue",
            "x-first-death-reason", "x-last-death-exchange", "x-last-death-queue", "x-last-death-reason");

    private final Channel channel;
    private final PrintStream out;
    private final long confirmTimeoutMillis;

    public DlqReplay(Channel channel, PrintStream out, long confirmTimeoutMillis) {
        this.channel = channel;
        this.out = out;
        this.confirmTimeoutMillis = confirmTimeoutMillis;
    }

    /** What one run did. */
    public record Result(int replayed, int kept, int listed) {
    }

    /** Where a parked message was first published, from its {@code x-death} record. */
    public record Origin(String exchange, String routingKey, String reason, long count) {
    }

    /**
     * Replays at most {@code max} messages of {@code queue}'s DLQ (bounded by its depth at the start,
     * so a message that fails again and is parked during the run is not replayed in a loop).
     */
    public Result replay(String queue, int max, boolean dryRun) throws IOException, InterruptedException {
        String dlq = queue + ".dlq";
        long depth = channel.queueDeclarePassive(dlq).getMessageCount();
        long limit = Math.min(depth, max);
        out.printf("dlq-replay: %s holds %d message(s); %s at most %d%n", dlq, depth,
                dryRun ? "listing" : "replaying", limit);

        Set<String> returned = ConcurrentHashMap.newKeySet();
        channel.addReturnListener(r -> returned.add(String.valueOf(r.getProperties().getMessageId())));
        channel.confirmSelect();

        List<Long> keep = new ArrayList<>();
        int replayed = 0;
        int listed = 0;
        try {
            for (long i = 0; i < limit; i++) {
                GetResponse response = channel.basicGet(dlq, false);
                if (response == null) {
                    break;
                }
                long tag = response.getEnvelope().getDeliveryTag();
                AMQP.BasicProperties properties = response.getProps();
                String messageId = String.valueOf(properties.getMessageId());
                Optional<Origin> origin = origin(properties.getHeaders(), queue);
                out.printf("dlq-replay: %s type=%s origin=%s%n", messageId, properties.getType(),
                        origin.map(o -> o.exchange() + "/" + o.routingKey() + " reason=" + o.reason()
                                + " deaths=" + o.count()).orElse("unknown"));
                if (dryRun) {
                    keep.add(tag);
                    listed++;
                    continue;
                }
                if (origin.isEmpty()) {
                    out.printf("dlq-replay: %s kept: no x-death record for %s%n", messageId, queue);
                    keep.add(tag);
                    continue;
                }
                returned.remove(messageId);
                channel.basicPublish(origin.get().exchange(), origin.get().routingKey(), true,
                        withoutDeathHeaders(properties), response.getBody());
                boolean confirmed;
                try {
                    confirmed = channel.waitForConfirms(confirmTimeoutMillis);
                } catch (TimeoutException e) {
                    confirmed = false;
                }
                if (!confirmed || returned.contains(messageId)) {
                    out.printf("dlq-replay: %s kept: %s%n", messageId, confirmed ? "unroutable" : "not confirmed");
                    keep.add(tag);
                    continue;
                }
                channel.basicAck(tag, false);
                replayed++;
            }
        } finally {
            // Explicit settlement with basic.reject (never basic.nack, ADR-0003): requeue keeps the
            // message parked in the DLQ. Closing the channel instead would count as a failed delivery.
            for (long tag : keep) {
                channel.basicReject(tag, true);
            }
        }
        int kept = keep.size() - listed;
        out.printf("dlq-replay: replayed %d, kept %d%s%n", replayed, kept, dryRun ? ", listed " + listed : "");
        return new Result(replayed, kept, listed);
    }

    /** The {@code x-death} record of {@code queue}: the exchange and first routing key it was published with. */
    @SuppressWarnings("unchecked")
    static Optional<Origin> origin(Map<String, Object> headers, String queue) {
        if (headers == null || !(headers.get("x-death") instanceof List<?> deaths)) {
            return Optional.empty();
        }
        for (Object death : deaths) {
            if (!(death instanceof Map<?, ?> record) || !queue.equals(String.valueOf(record.get("queue")))) {
                continue;
            }
            Object exchange = record.get("exchange");
            Object keys = record.get("routing-keys");
            if (exchange == null || String.valueOf(exchange).isEmpty() || !(keys instanceof List<?> routingKeys)
                    || routingKeys.isEmpty()) {
                return Optional.empty();
            }
            Object count = record.get("count");
            return Optional.of(new Origin(String.valueOf(exchange), String.valueOf(routingKeys.getFirst()),
                    String.valueOf(record.get("reason")), count instanceof Number n ? n.longValue() : 0));
        }
        return Optional.empty();
    }

    static AMQP.BasicProperties withoutDeathHeaders(AMQP.BasicProperties properties) {
        Map<String, Object> headers = new HashMap<>();
        if (properties.getHeaders() != null) {
            properties.getHeaders().forEach((name, value) -> {
                if (!DEATH_HEADERS.contains(name)) {
                    headers.put(name, value);
                }
            });
        }
        return properties.builder().headers(headers).deliveryMode(2).build();
    }

    public static void main(String[] args) {
        System.exit(run(args, System.getenv(), System.out, System.err));
    }

    static int run(String[] args, Map<String, String> env, PrintStream out, PrintStream err) {
        String queue = null;
        int max = Integer.MAX_VALUE;
        boolean dryRun = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--dry-run" -> dryRun = true;
                case "--max" -> max = i + 1 < args.length && args[i + 1].matches("\\d{1,9}") ? Integer.parseInt(args[++i]) : -1;
                default -> queue = queue == null && !args[i].startsWith("--") ? args[i] : null;
            }
        }
        if (queue == null || max < 0 || queue.endsWith(".dlq")) {
            err.println("usage: DlqReplay <main queue, e.g. inventory.commands.q> [--max N] [--dry-run]");
            return 2;
        }
        String user = env.get("RABBITMQ_ADMIN_USER");
        String password = env.get("RABBITMQ_ADMIN_PASSWORD");
        if (user == null || user.isBlank() || password == null || password.isEmpty()) {
            err.println("dlq-replay: RABBITMQ_ADMIN_USER and RABBITMQ_ADMIN_PASSWORD must be set");
            return 2;
        }
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(env.getOrDefault("RABBITMQ_HOST", "localhost"));
        factory.setPort(Integer.parseInt(env.getOrDefault("RABBITMQ_PORT", "5672")));
        factory.setVirtualHost(env.getOrDefault("RABBITMQ_VHOST", "dcp"));
        factory.setUsername(user);
        factory.setPassword(password);
        factory.setAutomaticRecoveryEnabled(false);
        try (Connection connection = factory.newConnection("dcp-dlq-replay");
             Channel channel = connection.createChannel()) {
            Result result = new DlqReplay(channel, out, 10_000).replay(queue, max, dryRun);
            return result.kept() == 0 ? 0 : 1;
        } catch (IOException | TimeoutException | RuntimeException e) {
            // RuntimeException: a channel closed by the broker (ACCESS_REFUSED, missing queue) surfaces
            // as ShutdownSignalException / AlreadyClosedException.
            err.println("dlq-replay: " + e.getMessage());
            return 2;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 2;
        }
    }
}
