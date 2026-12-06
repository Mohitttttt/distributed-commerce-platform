package com.dcp.order.config;

import com.dcp.events.inventory.InventoryContracts;
import com.dcp.events.payment.PaymentContracts;
import com.dcp.messaging.inbox.InboxHandlers;
import com.dcp.order.domain.ReconciliationBudget;
import com.dcp.order.domain.SagaTimings;
import com.dcp.order.order.CatalogClient;
import com.dcp.order.reconcile.CaseFenceHandler;
import com.dcp.order.reconcile.ParticipantClient;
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
@EnableConfigurationProperties({OrderProperties.class, SagaTimingProperties.class, ReconciliationProperties.class})
public class OrderConfig {

    static final String CATALOG_AUDIENCE = "catalog-service";
    static final String CATALOG_SCOPE = "catalog.products.read";
    static final String INVENTORY_AUDIENCE = "inventory-service";
    static final String INVENTORY_SCOPE = "inventory.reservations.read";
    static final String PAYMENT_AUDIENCE = "payment-service";
    static final String PAYMENT_SCOPE = "payment.payments.read";

    @Bean
    SagaTimings sagaTimings(SagaTimingProperties properties) {
        return properties.timings();
    }

    @Bean
    ReconciliationBudget reconciliationBudget(SagaTimingProperties properties) {
        SagaTimingProperties.Reconciliation r = properties.reconciliation();
        return new ReconciliationBudget(r.maxAutoAttempts(), r.backoff().initial(), r.backoff().max(),
                r.maxCasesPerOrder());
    }

    /**
     * Status queries (§6.8.2 step 3) with service tokens per audience; the status-query timeout makes
     * a slow participant "unreachable" (C2) rather than holding the claim.
     */
    @Bean
    ParticipantClient participantClient(RestClient.Builder builder, ServiceTokenClient tokens,
                                        ReconciliationProperties properties, SagaTimings timings) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(timings.statusQueryTimeout()).build());
        factory.setReadTimeout(timings.statusQueryTimeout());
        RestClient inventory = builder.clone().baseUrl(properties.inventoryUrl()).requestFactory(factory)
                .requestInterceptor(new ServiceTokenInterceptor(tokens, INVENTORY_AUDIENCE, INVENTORY_SCOPE)).build();
        RestClient payment = builder.clone().baseUrl(properties.paymentUrl()).requestFactory(factory)
                .requestInterceptor(new ServiceTokenInterceptor(tokens, PAYMENT_AUDIENCE, PAYMENT_SCOPE)).build();
        return new ParticipantClient(inventory, payment);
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
    InboxHandlers inboxHandlers(SagaEngine engine, CaseFenceHandler caseFences) {
        // Fence replies with sagaId = null belong to a fence-only CLOSE of a reconciliation case (§6.2.6).
        return new InboxHandlers()
                .on(InventoryContracts.ORDER_FENCED, e -> {
                    if (e.payload().sagaId() == null && e.payload().caseId() != null) {
                        caseFences.fenced(e, "INVENTORY", e.payload().orderId(), e.payload().caseId(),
                                e.payload().controlOperationId(), e.payload().acceptedGeneration());
                    } else {
                        engine.inventoryFenced(e);
                    }
                })
                .on(InventoryContracts.ORDER_FENCE_REJECTED, e -> {
                    if (e.payload().sagaId() == null && e.payload().caseId() != null) {
                        caseFences.rejected(e, "INVENTORY", e.payload().orderId(), e.payload().caseId(),
                                e.payload().reason());
                    } else {
                        engine.inventoryFenceRejected(e);
                    }
                })
                .on(InventoryContracts.RESERVED, engine::inventoryReserved)
                .on(InventoryContracts.RESERVATION_FAILED, engine::inventoryReservationFailed)
                .on(InventoryContracts.RESERVATION_EXPIRED, engine::reservationExpired)
                .on(InventoryContracts.COMMITTED, engine::inventoryCommitted)
                .on(InventoryContracts.COMMIT_FAILED, engine::inventoryCommitFailed)
                .on(InventoryContracts.RELEASED, engine::inventoryReleased)
                .on(InventoryContracts.RESTOCKED, engine::inventoryRestocked)
                .on(InventoryContracts.STALE_COMMAND_REJECTED, e -> engine.staleRejected(e, e.payload().orderId(),
                        e.payload().sagaId(), e.payload().sagaGeneration(), e.payload().step()))
                .on(PaymentContracts.ORDER_FENCED, e -> {
                    if (e.payload().sagaId() == null && e.payload().caseId() != null) {
                        caseFences.fenced(e, "PAYMENT", e.payload().orderId(), e.payload().caseId(),
                                e.payload().controlOperationId(), e.payload().acceptedGeneration());
                    } else {
                        engine.paymentFenced(e);
                    }
                })
                .on(PaymentContracts.ORDER_FENCE_REJECTED, e -> {
                    if (e.payload().sagaId() == null && e.payload().caseId() != null) {
                        caseFences.rejected(e, "PAYMENT", e.payload().orderId(), e.payload().caseId(),
                                e.payload().reason());
                    } else {
                        engine.paymentFenceRejected(e);
                    }
                })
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
