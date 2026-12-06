package com.dcp.payment.config;

import com.dcp.events.payment.PaymentContracts;
import com.dcp.messaging.inbox.InboxHandlers;
import com.dcp.payment.command.PaymentCommandService;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The messages Payment consumes (PROJECT_SPEC.md §4.6, §6.3): saga commands from
 * {@code payment.commands.q}, publishable only by order-service.
 */
@Configuration(proxyBeanMethods = false)
public class MessagingConfig {

    @Bean
    InboxHandlers inboxHandlers(PaymentCommandService commands) {
        return new InboxHandlers()
                .on(PaymentContracts.FENCE_ORDER, commands::fence)
                .on(PaymentContracts.AUTHORIZE, commands::authorize)
                .on(PaymentContracts.CAPTURE, commands::capture)
                .on(PaymentContracts.VOID, commands::voidPayment)
                .on(PaymentContracts.REFUND, commands::refund);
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
