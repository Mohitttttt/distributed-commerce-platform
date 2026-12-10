package com.dcp.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.dcp.e2e.Platform.Product;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Killing a service mid-saga (R4, F19, F5): the saga completes, hands off, or opens an alerted case,
 * and no order is left silently non-final. Services are killed hard (no graceful shutdown) and
 * restarted through {@link ServiceControl}.
 *
 * <p>Expected environment (README "End-to-end tests"): Payment latency 3 s; Order's
 * {@code step-timeout} 5 s and {@code pre-commit-deadline} 30 s, so the deadline scenario finishes in
 * about a minute.
 */
class ResilienceIT {

    private static Platform platform;

    @BeforeAll
    static void platform() {
        platform = Platform.get();
    }

    @Test
    void r4TheOrchestratorKilledMidSagaResumesAfterRestartAndConfirms() {
        Product product = platform.product("21.00", 3);
        UUID orderId = platform.placeOrder(product, 1);
        // Inventory is reserved and the authorization is in flight (3 s of simulated latency).
        platform.awaitStatus(orderId, Duration.ofSeconds(30), "INVENTORY_RESERVED", "PAYMENT_AUTHORIZED");

        ServiceControl.kill("order-service");
        try {
            // The outage itself, not a synchronization wait: Order stays down for 5 s while replies
            // queue up in order.replies.q (nothing can be polled meanwhile: Order is the API).
            sleep(Duration.ofSeconds(5));
        } finally {
            ServiceControl.start("order-service");
        }

        JsonNode order = platform.awaitStatus(orderId, Duration.ofSeconds(120), "CONFIRMED");
        assertThat(order.path("saga").path("type").asString()).isEqualTo("PLACEMENT");
        assertThat(platform.stock(product.sku()).path("onHand").asInt()).isEqualTo(2);
        assertThat(platform.payment(orderId).path("payment").path("status").asString()).isEqualTo("CAPTURED");
    }

    @Test
    void r4AParticipantDownPastThePreCommitDeadlineEndsCancelledOnceItReturns() {
        Product product = platform.product("8.00", 2);
        ServiceControl.kill("payment-service");
        UUID orderId;
        try {
            UUID placed = platform.placeOrder(product, 1);
            orderId = placed;
            // Payment never acknowledges its fence: after the step's attempts the saga suspends under an
            // OUTCOME_UNRESOLVED reconciliation case. Nothing may decide the order while a participant's
            // state is unknown, not even past the pre-commit deadline (30 s here): it stays PENDING.
            await().during(Duration.ofSeconds(45)).atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(3))
                    .until(() -> platform.order(placed).path("status").asString(), "PENDING"::equals);
        } finally {
            ServiceControl.start("payment-service");
        }

        // Reconciliation reaches Payment again, the fence is acknowledged, and the now-overdue pre-commit
        // deadline hands off to cancellation, which compensates from the fence snapshots.
        JsonNode order = platform.awaitStatus(orderId, Duration.ofSeconds(240), "CANCELLED");
        assertThat(order.path("saga").path("type").asString()).isEqualTo("CANCELLATION");
        assertThat(order.path("saga").path("trigger").asString()).isEqualTo("PRE_COMMIT_DEADLINE");
        JsonNode stock = platform.stock(product.sku());
        assertThat(stock.path("onHand").asInt()).isEqualTo(2);
        assertThat(stock.path("reserved").asInt()).isZero();
        String payment = Platform.text(platform.payment(orderId).path("payment").path("status"), "NONE");
        assertThat(payment).as("no funds held").isIn("NONE", "VOIDED");
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
