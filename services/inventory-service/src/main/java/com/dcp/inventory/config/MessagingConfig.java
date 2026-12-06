package com.dcp.inventory.config;

import com.dcp.events.catalog.CatalogEvents;
import com.dcp.events.inventory.InventoryContracts;
import com.dcp.inventory.command.InventoryCommandService;
import com.dcp.inventory.stock.StockService;
import com.dcp.messaging.inbox.InboxHandlers;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The messages inventory consumes (PROJECT_SPEC.md §6.3, §4.4): saga commands from
 * {@code inventory.commands.q} (publishable only by order-service) and {@code ProductCreated} from
 * {@code inventory.events.q}.
 */
@Configuration(proxyBeanMethods = false)
public class MessagingConfig {

    @Bean
    InboxHandlers inboxHandlers(InventoryCommandService commands, StockService stock) {
        return new InboxHandlers()
                .on(InventoryContracts.FENCE_ORDER, commands::fence)
                .on(InventoryContracts.RESERVE, commands::reserve)
                .on(InventoryContracts.COMMIT, commands::commit)
                .on(InventoryContracts.RELEASE, commands::release)
                .on(InventoryContracts.RESTOCK, commands::restock)
                .on(CatalogEvents.PRODUCT_CREATED, envelope -> stock.productCreated(envelope.payload()));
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
