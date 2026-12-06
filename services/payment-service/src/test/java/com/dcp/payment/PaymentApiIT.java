package com.dcp.payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.payment.Api.Response;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Payment status queries (§4.6, §6.8): the internal query needs a service token for payment-service
 * with {@code payment.payments.read}; the admin query needs an ADMIN user; nothing else is served.
 */
class PaymentApiIT extends AbstractPaymentIT {

    private static final String ORDER_SERVICE = TOKENS.service("order-service", "payment-service",
            "payment.payments.read");

    @Test
    void theInternalQueryReturnsGenerationPaymentAndReceipts() {
        Saga saga = placement();
        saga.authorize(AMOUNT);
        Api api = new Api("http://localhost:" + port);

        Response response = api.get("/internal/v1/payments?orderId=" + saga.orderId, ORDER_SERVICE).assertStatus(200);

        assertThat(response.json().get("acceptedGeneration").asLong()).isEqualTo(1);
        assertThat(response.json().get("payment").get("status").asString()).isEqualTo("AUTHORIZED");
        assertThat(response.json().get("payment").get("amount").decimalValue()).isEqualByComparingTo(AMOUNT);
        assertThat(response.json().get("receipts").get(0).get("commandType").asString()).isEqualTo("AuthorizePayment");

        Response unknown = api.get("/internal/v1/payments?orderId=" + UUID.randomUUID(), ORDER_SERVICE)
                .assertStatus(200);
        assertThat(unknown.json().get("acceptedGeneration").asLong()).isZero();
        assertThat(unknown.json().get("payment").isNull()).isTrue();
    }

    @Test
    void accessIsLimitedToTheReconcilerAndAdministrators() {
        Api api = new Api("http://localhost:" + port);
        String path = "/internal/v1/payments?orderId=" + UUID.randomUUID();
        String admin = TOKENS.admin(UUID.randomUUID().toString());

        assertThat(api.get(path, admin).status()).isEqualTo(403);
        assertThat(api.get(path, TOKENS.service("order-service", "payment-service", "catalog.products.read"))
                .status()).isEqualTo(403);
        assertThat(api.get(path, TOKENS.service("order-service", "inventory-service", "payment.payments.read"))
                .status()).as("token minted for another service").isEqualTo(401);
        assertThat(api.get(path, null).status()).isEqualTo(401);

        String admins = "/api/v1/payments?orderId=" + UUID.randomUUID();
        assertThat(api.get(admins, admin).status()).isEqualTo(200);
        assertThat(api.get(admins, TOKENS.customer(UUID.randomUUID().toString())).status()).isEqualTo(403);
        assertThat(api.get(admins, ORDER_SERVICE).status()).isEqualTo(403);
        assertThat(api.get("/api/v1/payments/anything", admin).status()).isEqualTo(403);
    }
}
