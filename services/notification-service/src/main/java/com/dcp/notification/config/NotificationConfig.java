package com.dcp.notification.config;

import com.dcp.events.identity.IdentityEvents;
import com.dcp.events.order.OrderEvents;
import com.dcp.messaging.inbox.InboxHandlers;
import com.dcp.notification.delivery.LogNotifier;
import com.dcp.notification.delivery.Notifier;
import com.dcp.notification.delivery.SmtpNotifier;
import com.dcp.notification.domain.NotificationType;
import com.dcp.notification.domain.Templates;
import com.dcp.notification.notification.NotificationService;
import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The events Notification consumes from {@code notification.events.q} (PROJECT_SPEC.md §4.7): the
 * four order outcomes, operator notifications for reconciliation cases, and registrations. Each
 * contract fixes the exchange and routing key, so only the publisher the broker allows for that key
 * can produce it (§7.1).
 */
@Configuration(proxyBeanMethods = false)
public class NotificationConfig {

    @Bean
    InboxHandlers inboxHandlers(NotificationService notifications) {
        return new InboxHandlers()
                .onSelfTransacted(IdentityEvents.USER_REGISTERED, notifications::userRegistered)
                .onSelfTransacted(OrderEvents.ORDER_CONFIRMED, e -> notifications.notify(e,
                        Templates.order(NotificationType.ORDER_CONFIRMED, e.payload())))
                .onSelfTransacted(OrderEvents.ORDER_REJECTED, e -> notifications.notify(e,
                        Templates.order(NotificationType.ORDER_REJECTED, e.payload())))
                .onSelfTransacted(OrderEvents.ORDER_CANCELLED, e -> notifications.notify(e,
                        Templates.order(NotificationType.ORDER_CANCELLED, e.payload())))
                .onSelfTransacted(OrderEvents.ORDER_REFUNDED, e -> notifications.notify(e,
                        Templates.order(NotificationType.ORDER_REFUNDED, e.payload())))
                .onSelfTransacted(OrderEvents.ORDER_RECONCILIATION_REQUIRED, e -> notifications.notify(e,
                        Templates.reconciliationRequired(e.payload())));
    }

    @Bean
    @ConditionalOnMissingBean
    Notifier notifier(NotificationProperties properties) {
        if (properties.delivery().equals("smtp")) {
            NotificationProperties.Smtp smtp = properties.smtp();
            return new SmtpNotifier(smtp.host(), smtp.port(), smtp.from(), smtp.heloName(), smtp.timeout());
        }
        return new LogNotifier();
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    TransactionTemplate transactionTemplate(PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }
}
