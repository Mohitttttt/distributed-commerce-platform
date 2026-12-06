package com.dcp.notification.notification;

import com.dcp.events.MessageEnvelope;
import com.dcp.events.identity.IdentityEvents.UserRegistered;
import com.dcp.messaging.inbox.PermanentMessageException;
import com.dcp.notification.config.NotificationProperties;
import com.dcp.notification.delivery.DeliveryException;
import com.dcp.notification.delivery.Message;
import com.dcp.notification.delivery.Notifier;
import com.dcp.notification.domain.Draft;
import com.dcp.notification.domain.NotificationType.Audience;
import com.dcp.notification.domain.NotificationType.Channel;
import com.dcp.notification.domain.Templates;
import com.dcp.notification.notification.NotificationRepository.Attempt;
import com.dcp.notification.notification.NotificationRepository.Claim;
import com.dcp.web.id.UuidV7;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Turns one event into one delivered notification (PROJECT_SPEC.md §4.7, ADR-0009). The handlers are
 * self-transacted ({@code InboxHandlers.onSelfTransacted}): no database transaction is open while a
 * message is sent, and the inbox row is written only after this returns. For each event:
 *
 * <ol>
 *   <li>a short transaction creates the notification (unique {@code source_event_id}), claims it for
 *       {@code claim-lease} and counts the attempt. A notification already {@code SENT} is not sent
 *       again; one already {@code FAILED} was parked, so the event is parked too; one claimed by a
 *       concurrent delivery of the same event is left to it and this delivery is retried later;</li>
 *   <li>the message is sent with no transaction open;</li>
 *   <li>a second short transaction records the result and releases the claim. A transient failure is
 *       rethrown, so the broker redelivers the event after a delay; on the last delivery the queue
 *       allows ({@code max-attempts}) the notification is marked {@code FAILED} and the broker parks
 *       the event in {@code notification.events.q.dlq}. A permanent failure marks it {@code FAILED}
 *       and rejects the event to the DLQ at once.</li>
 * </ol>
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private final NotificationRepository repository;
    private final Notifier notifier;
    private final NotificationProperties properties;
    private final TransactionTemplate own;
    private final Clock clock;
    private final MeterRegistry meters;

    public NotificationService(NotificationRepository repository, Notifier notifier, NotificationProperties properties,
                               PlatformTransactionManager transactionManager, Clock clock, MeterRegistry meters) {
        this.repository = repository;
        this.notifier = notifier;
        this.properties = properties;
        this.own = new TransactionTemplate(transactionManager);
        this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
        this.meters = meters;
    }

    /** Records the address and sends the welcome notification to it. */
    public void userRegistered(MessageEnvelope<UserRegistered> envelope) {
        UserRegistered e = envelope.payload();
        if (e.userId() == null || e.email() == null || e.registeredAt() == null) {
            throw new PermanentMessageException("UserRegistered needs userId, email and registeredAt");
        }
        own.executeWithoutResult(s -> repository.saveRecipient(e.userId(), e.email(), envelope.messageId(),
                e.registeredAt()));
        deliver(envelope, Templates.userRegistered(e), Optional.of(e.email()));
    }

    public void notify(MessageEnvelope<?> envelope, Draft draft) {
        Optional<String> address = draft.type().audience() == Audience.OPERATOR
                ? Optional.of(properties.operatorAddress())
                : repository.recipientEmail(draft.userId());
        deliver(envelope, draft, address);
    }

    private void deliver(MessageEnvelope<?> envelope, Draft draft, Optional<String> address) {
        Channel channel = address.isPresent() ? Channel.EMAIL : Channel.IN_APP;
        Claim claim = own.execute(s -> repository.claim(UuidV7.generate(clock), envelope.messageId(),
                envelope.messageType(), draft, channel, address.orElse(null), properties.claimLease()));
        switch (claim.outcome()) {
            case ALREADY_SENT -> {
                count(draft, "already_sent");
                return;
            }
            case ALREADY_FAILED -> throw new PermanentMessageException("notification for event "
                    + envelope.messageId() + " already failed and was parked");
            case BUSY -> throw new IllegalStateException("notification for event " + envelope.messageId()
                    + " is being delivered by a concurrent delivery; the broker retries this one");
            case CLAIMED -> { }
        }
        Attempt attempt = claim.attempt();
        try {
            if (attempt.channel() == Channel.EMAIL) {
                notifier.deliver(new Message(attempt.id(), attempt.recipient(), attempt.subject(), attempt.body()));
            }
        } catch (DeliveryException e) {
            boolean last = e.permanent() || attempt.attempts() >= properties.maxAttempts();
            own.executeWithoutResult(s -> repository.failed(attempt.id(), e.getMessage(), last));
            count(draft, e.permanent() ? "permanent_failure" : last ? "exhausted" : "retry");
            log.warn("Notification {} ({}) attempt {} of {} failed{}: {}", attempt.id(), draft.type(),
                    attempt.attempts(), properties.maxAttempts(), last ? "; parked" : "; will be retried",
                    e.getMessage());
            if (e.permanent()) {
                throw new PermanentMessageException("undeliverable notification " + attempt.id() + ": "
                        + e.getMessage());
            }
            throw e;
        } catch (RuntimeException unexpected) {
            // Release the claim at once, so the broker's redelivery is not refused as BUSY until the lease ends.
            boolean last = attempt.attempts() >= properties.maxAttempts();
            own.executeWithoutResult(s -> repository.failed(attempt.id(), "unexpected: " + unexpected, last));
            count(draft, last ? "exhausted" : "retry");
            throw unexpected;
        }
        own.executeWithoutResult(s -> repository.sent(attempt.id()));
        count(draft, "sent");
    }

    private void count(Draft draft, String outcome) {
        meters.counter("notifications", "type", draft.type().name(), "outcome", outcome).increment();
    }
}
