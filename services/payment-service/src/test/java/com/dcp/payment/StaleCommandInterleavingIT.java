package com.dcp.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.dcp.payment.command.Reply;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Property test (Phase 5 exit criterion, ADR-0008): seeded-random interleavings of successor fences
 * and business commands from current and superseded sagas against the real payment participant.
 * jqwik is not an approved dependency (ADR-0001), so the generator is a seeded {@link Random}; the
 * seed is printed on failure and can be pinned with {@code -Ddcp.property.seed}.
 *
 * <p>Properties: a command whose generation is not the accepted one never changes the payment and is
 * answered {@code StaleSagaCommandRejected}; a command of the accepted generation is never answered
 * stale; the accepted generation only grows by exactly one per accepted fence; an order never has
 * more than one pending refund.
 */
class StaleCommandInterleavingIT extends AbstractPaymentIT {

    static final BigDecimal AMOUNT = new BigDecimal("25.00");
    static final String STALE = "StaleSagaCommandRejected";

    record Row(String status, long version, int refunds) {
    }

    Row row(UUID orderId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT status, version FROM payment WHERE order_id = ?",
                orderId);
        int refunds = jdbc.queryForObject("SELECT count(*) FROM refund_attempt WHERE order_id = ?", Integer.class,
                orderId);
        return rows.isEmpty() ? new Row(null, -1, refunds)
                : new Row((String) rows.getFirst().get("status"), ((Number) rows.getFirst().get("version")).longValue(),
                        refunds);
    }

    long accepted(UUID orderId) {
        return jdbc.queryForList("SELECT accepted_generation FROM payment_order_fence WHERE order_id = ?", Long.class,
                orderId).stream().findFirst().orElse(0L);
    }

    @Test
    void staleCommandsNeverChangeThePaymentUnderRandomInterleavings() {
        long seed = Long.getLong("dcp.property.seed", System.nanoTime());
        Random random = new Random(seed);
        int staleChecked = 0;
        int currentChecked = 0;
        for (int order = 0; order < 25; order++) {
            UUID orderId = UUID.randomUUID();
            List<Saga> sagas = new ArrayList<>();
            sagas.add(new Saga(orderId, 1));
            sagas.getFirst().fence();
            for (int action = 0; action < 30; action++) {
                String where = "seed=" + seed + " order=" + order + " action=" + action;
                try {
                    long acceptedBefore = accepted(orderId);
                    if (random.nextInt(6) == 0) {
                        // A successor fence (§6.2.6): accepted exactly once, generation + 1.
                        Saga successor = new Saga(orderId, acceptedBefore + 1);
                        assertThat(successor.fence().type()).as(where).isEqualTo("OrderFenced");
                        assertThat(accepted(orderId)).as(where).isEqualTo(acceptedBefore + 1);
                        sagas.add(successor);
                        continue;
                    }
                    Saga saga = sagas.get(random.nextInt(sagas.size()));
                    boolean current = saga.generation == acceptedBefore;
                    Row before = row(orderId);
                    Optional<Reply> reply = switch (random.nextInt(4)) {
                        case 0 -> saga.authorize(AMOUNT);
                        case 1 -> saga.capture();
                        case 2 -> saga.voidPayment();
                        default -> saga.refund(UUID.randomUUID(), AMOUNT);
                    };
                    Row after = row(orderId);
                    if (current) {
                        currentChecked++;
                        reply.ifPresent(r -> assertThat(r.type()).as(where).isNotEqualTo(STALE));
                    } else {
                        staleChecked++;
                        assertThat(reply).as(where).isPresent();
                        assertThat(reply.get().type()).as(where).isEqualTo(STALE);
                        assertThat(after).as(where + ": a stale command changed the payment").isEqualTo(before);
                    }
                    assertThat(accepted(orderId)).as(where + ": a command moved the fence").isEqualTo(acceptedBefore);
                    assertThat(jdbc.queryForObject("SELECT count(*) FROM refund_attempt WHERE order_id = ? "
                            + "AND status = 'PENDING'", Integer.class, orderId)).as(where).isLessThanOrEqualTo(1);
                } catch (AssertionError e) {
                    fail("Property failed (" + where + "); rerun with -Ddcp.property.seed=" + seed + ": "
                            + e.getMessage(), e);
                }
            }
        }
        assertThat(staleChecked).as("stale interleavings exercised").isGreaterThan(50);
        assertThat(currentChecked).as("current-generation commands exercised").isGreaterThan(50);
    }
}
