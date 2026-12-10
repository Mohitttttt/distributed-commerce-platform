package com.dcp.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.e2e.Platform.Product;
import com.dcp.e2e.Platform.Response;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The order lifecycle end to end (PROJECT_SPEC.md §14, E2E row): confirmed, rejected, payment
 * declined, customer cancel and admin refund, plus the idempotent retry of R3. Each scenario checks
 * the order and what the participants hold afterwards (I1–I5, R5), all through the gateway.
 *
 * <p>Expected environment (see README "End-to-end tests"): Payment's simulated latency is 3 s, so a
 * cancel sent right after placement arrives before the saga commits; the payment simulation declines
 * 666.66.
 */
class OrderLifecycleIT {

    private static final Duration SAGA = Duration.ofSeconds(90);
    private static Platform platform;

    @BeforeAll
    static void platform() {
        platform = Platform.get();
    }

    @Test
    void aConfirmedOrderHoldsCommittedStockAndACapturedPayment() {
        Product product = platform.product("19.99", 5);
        UUID orderId = platform.placeOrder(product, 2);

        JsonNode order = platform.awaitStatus(orderId, SAGA, "CONFIRMED");
        assertThat(Platform.amount(order.path("totalAmount"))).isEqualByComparingTo("39.98");
        JsonNode stock = platform.stock(product.sku());
        assertThat(stock.path("onHand").asInt()).as("committed units leave on-hand stock").isEqualTo(3);
        assertThat(stock.path("reserved").asInt()).isZero();
        JsonNode payment = platform.payment(orderId).path("payment");
        assertThat(payment.path("status").asString()).isEqualTo("CAPTURED");
        assertThat(Platform.amount(payment.path("amount"))).isEqualByComparingTo("39.98");
    }

    @Test
    void anOrderBeyondTheStockIsRejectedAndHoldsNothing() {
        Product product = platform.product("5.00", 1);
        UUID orderId = platform.placeOrder(product, 2);

        platform.awaitStatus(orderId, SAGA, "REJECTED");
        JsonNode stock = platform.stock(product.sku());
        assertThat(stock.path("available").asInt()).isEqualTo(1);
        assertThat(stock.path("reserved").asInt()).isZero();
        assertThat(Platform.text(platform.payment(orderId).path("payment").path("status"), "NONE"))
                .as("no payment was attempted").isEqualTo("NONE");
    }

    @Test
    void aDeclinedPaymentCancelsTheOrderAndReleasesTheStock() {
        Product product = platform.product("333.33", 3);   // 2 x 333.33 = 666.66: declined by the simulation
        UUID orderId = platform.placeOrder(product, 2);

        JsonNode order = platform.awaitStatus(orderId, SAGA, "CANCELLED");
        assertThat(order.path("saga").path("trigger").asString()).isEqualTo("PAYMENT_DECLINED");
        JsonNode stock = platform.stock(product.sku());
        assertThat(stock.path("available").asInt()).as("released").isEqualTo(3);
        assertThat(stock.path("reserved").asInt()).isZero();
        assertThat(platform.payment(orderId).path("payment").path("status").asString()).isEqualTo("DECLINED");
    }

    @Test
    void aCustomerCancelBeforeCommitCancelsTheOrderAndHoldsNothing() {
        Product product = platform.product("12.50", 4);
        UUID orderId = platform.placeOrder(product, 1);

        Response cancel = platform.cancel(orderId);
        assertThat(cancel.status()).as("cancel: %s", cancel.body()).isEqualTo(202);

        JsonNode order = platform.awaitStatus(orderId, SAGA, "CANCELLED");
        assertThat(order.path("saga").path("type").asString()).isEqualTo("CANCELLATION");
        assertThat(order.path("saga").path("trigger").asString()).isEqualTo("CUSTOMER_CANCEL");
        JsonNode stock = platform.stock(product.sku());
        assertThat(stock.path("onHand").asInt()).isEqualTo(4);
        assertThat(stock.path("reserved").asInt()).isZero();
        String payment = Platform.text(platform.payment(orderId).path("payment").path("status"), "NONE");
        assertThat(payment).as("no funds held").isIn("NONE", "VOIDED", "DECLINED");
        assertThat(platform.cancel(orderId).status()).as("a second cancel is idempotent or refused, never a "
                + "second saga").isIn(202, 409);
    }

    @Test
    void anAdminRefundReturnsFundsAndRestocks() {
        Product product = platform.product("40.00", 2);
        UUID orderId = platform.placeOrder(product, 2);
        platform.awaitStatus(orderId, SAGA, "CONFIRMED");
        assertThat(platform.stock(product.sku()).path("onHand").asInt()).isZero();

        Response refund = platform.adminRefund(orderId);
        assertThat(refund.status()).as("refund: %s", refund.body()).isEqualTo(202);

        JsonNode order = platform.awaitStatus(orderId, SAGA, "REFUNDED");
        assertThat(order.path("saga").path("type").asString()).isEqualTo("REFUND");
        assertThat(platform.stock(product.sku()).path("onHand").asInt()).as("restocked").isEqualTo(2);
        assertThat(platform.payment(orderId).path("payment").path("status").asString()).isEqualTo("REFUNDED");
        assertThat(platform.adminRefund(orderId).status()).as("F32: no second refund").isEqualTo(409);
    }

    @Test
    void r3ARetriedRequestWithTheSameKeyCreatesOneOrder() {
        Product product = platform.product("3.00", 10);
        String key = UUID.randomUUID().toString();

        Response first = platform.placeOrder(product, 1, key);
        Response retry = platform.placeOrder(product, 1, key);
        assertThat(first.status()).isEqualTo(202);
        assertThat(retry.status()).isEqualTo(202);
        UUID orderId = UUID.fromString(first.json().path("id").asString());
        assertThat(retry.json().path("id").asString()).isEqualTo(orderId.toString());

        platform.awaitStatus(orderId, SAGA, "CONFIRMED");
        assertThat(platform.stock(product.sku()).path("onHand").asInt()).as("one order, one unit").isEqualTo(9);
        assertThat(Platform.amount(platform.payment(orderId).path("payment").path("amount")))
                .isEqualByComparingTo(new BigDecimal("3.00"));
    }
}
