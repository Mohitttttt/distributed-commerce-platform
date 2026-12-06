package com.dcp.order.config;

import com.dcp.events.inventory.InventoryContracts;
import com.dcp.events.payment.PaymentContracts;
import com.dcp.messaging.inbox.InboxHandlers;
import com.dcp.order.domain.SagaTimings;
import com.dcp.order.order.CatalogClient;
import com.dcp.order.saga.SagaEngine;
import com.dcp.web.serviceauth.ServiceTokenClient;
import com.dcp.web.serviceauth.ServiceTokenInterceptor;
import java.net.http.HttpClient;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

/**
 * Wiring of the orchestrator: the validated saga timings (startup fails on an inconsistent
 * configuration, §6.7 rule 2), the Catalog client with a service token, and the reply handlers
 * consumed from {@code order.replies.q} (only inventory-service and payment-service can publish them).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({OrderProperties.class, SagaTimingProperties.class})
public class OrderConfig {

    static final String CATALOG_AUDIENCE = "catalog-service";
    static final String CATALOG_SCOPE = "catalog.products.read";

    @Bean
    SagaTimings sagaTimings(SagaTimingProperties properties) {
        return properties.timings();
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    TransactionTemplate transactionTemplate(PlatformTransactionManager transactionManager) {
        return new TransactionTemplate(transactionManager);
    }

    @Bean
    ServiceTokenClient serviceTokenClient(RestClient.Builder builder, OrderProperties properties, Clock clock) {
        OrderProperties.ServiceClient client = properties.serviceClient();
        return new ServiceTokenClient(builder.clone(), client.tokenUri(), client.clientId(), client.clientSecret(),
                clock);
    }

    @Bean
    CatalogClient catalogClient(RestClient.Builder builder, ServiceTokenClient tokens, OrderProperties properties) {
        OrderProperties.Catalog catalog = properties.catalog();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(catalog.timeout()).build());
        factory.setReadTimeout(catalog.timeout());
        RestClient client = builder.clone().baseUrl(catalog.baseUrl()).requestFactory(factory)
                .requestInterceptor(new ServiceTokenInterceptor(tokens, CATALOG_AUDIENCE, CATALOG_SCOPE)).build();
        return new CatalogClient(client, catalog);
    }

    @Bean
    InboxHandlers inboxHandlers(SagaEngine engine) {
        return new InboxHandlers()
                .on(InventoryContracts.ORDER_FENCED, engine::inventoryFenced)
                .on(InventoryContracts.ORDER_FENCE_REJECTED, engine::inventoryFenceRejected)
                .on(InventoryContracts.RESERVED, engine::inventoryReserved)
                .on(InventoryContracts.RESERVATION_FAILED, engine::inventoryReservationFailed)
                .on(InventoryContracts.RESERVATION_EXPIRED, engine::reservationExpired)
                .on(InventoryContracts.COMMITTED, engine::inventoryCommitted)
                .on(InventoryContracts.COMMIT_FAILED, engine::inventoryCommitFailed)
                .on(InventoryContracts.RELEASED, engine::inventoryReleased)
                .on(InventoryContracts.RESTOCKED, engine::inventoryRestocked)
                .on(InventoryContracts.STALE_COMMAND_REJECTED, e -> engine.staleRejected(e, e.payload().orderId(),
                        e.payload().sagaId(), e.payload().sagaGeneration(), e.payload().step()))
                .on(PaymentContracts.ORDER_FENCED, engine::paymentFenced)
                .on(PaymentContracts.ORDER_FENCE_REJECTED, engine::paymentFenceRejected)
                .on(PaymentContracts.AUTHORIZED, engine::paymentAuthorized)
                .on(PaymentContracts.DECLINED, engine::paymentDeclined)
                .on(PaymentContracts.CAPTURED, engine::paymentCaptured)
                .on(PaymentContracts.CAPTURE_FAILED, engine::paymentCaptureFailed)
                .on(PaymentContracts.VOIDED, engine::paymentVoided)
                .on(PaymentContracts.VOID_REJECTED, engine::paymentVoidRejected)
                .on(PaymentContracts.REFUNDED, engine::paymentRefunded)
                .on(PaymentContracts.REFUND_FAILED, engine::paymentRefundFailed)
                .on(PaymentContracts.STALE_COMMAND_REJECTED, e -> engine.staleRejected(e, e.payload().orderId(),
                        e.payload().sagaId(), e.payload().sagaGeneration(), e.payload().step()));
    }
}
