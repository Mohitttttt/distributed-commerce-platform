package com.dcp.messaging.outbox;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One relay cycle in three strictly separate stages (PROJECT_SPEC.md §7.3): claim (short
 * transaction, commits a database-time lease), publish (no transaction, no connection held), then
 * complete (short transaction, conditional on the claim token so a stale relay changes nothing).
 *
 * <p>Outcomes: routed → published; unroutable on a route where subscribers are optional →
 * published with a note (counted); unroutable elsewhere or a definite failure → retried with
 * capped exponential backoff; ambiguous → nothing is written, the claim expires and the row is
 * republished (consumers deduplicate on {@code messageId}).
 */
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxStore store;
    private final OutboxPublisher publisher;
    private final OutboxProperties properties;
    private final MeterRegistry meters;

    public OutboxRelay(OutboxStore store, OutboxPublisher publisher, OutboxProperties properties,
                       MeterRegistry meters) {
        this.store = store;
        this.publisher = publisher;
        this.properties = properties;
        this.meters = meters == null ? new SimpleMeterRegistry() : meters;
    }

    /** Runs one cycle and returns the number of rows claimed. */
    public int relayOnce() {
        List<ClaimedMessage> claimed = store.claim();
        if (claimed.isEmpty()) {
            return 0;
        }
        List<PublishOutcome> outcomes = publisher.publish(claimed);
        List<ClaimedMessage> routed = new ArrayList<>();
        List<ClaimedMessage> unroutableOptional = new ArrayList<>();
        for (int i = 0; i < claimed.size(); i++) {
            ClaimedMessage message = claimed.get(i);
            switch (outcomes.get(i)) {
                case PublishOutcome.Routed r -> routed.add(message);
                case PublishOutcome.Unroutable u when properties.subscriberOptional(message.exchange(),
                        message.routingKey()) -> unroutableOptional.add(message);
                case PublishOutcome.Unroutable u -> fail(message, "unroutable", "unroutable: " + u.reason());
                case PublishOutcome.Failed f -> fail(message, "failed", f.reason());
                case PublishOutcome.Ambiguous a -> {
                    count("outbox_publish_failures", "kind", "ambiguous");
                    log.warn("Outbox message {} ({}): outcome unknown ({}); it will be republished after its "
                            + "claim expires", message.id(), message.messageType(), a.reason());
                }
            }
        }
        int published = store.markPublished(routed, null);
        int optional = store.markPublished(unroutableOptional, "unroutable: no subscriber bound");
        meters.counter("outbox_published", "outcome", "routed").increment(published);
        meters.counter("outbox_published", "outcome", "no-subscriber").increment(optional);
        if (published + optional < routed.size() + unroutableOptional.size()) {
            log.warn("{} outbox completions matched no row: their claims had expired and been taken over",
                    routed.size() + unroutableOptional.size() - published - optional);
        }
        return claimed.size();
    }

    public int purgePublished() {
        return store.purgePublished();
    }

    private void fail(ClaimedMessage message, String kind, String reason) {
        count("outbox_publish_failures", "kind", kind);
        log.warn("Outbox message {} ({} to {}/{}) not published: {}; retrying with backoff", message.id(),
                message.messageType(), message.exchange(), message.routingKey(), reason);
        store.markFailed(message, reason);
    }

    private void count(String name, String tag, String value) {
        meters.counter(name, tag, value).increment();
    }
}
