package com.dcp.inventory.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.events.inventory.InventoryMessages.Line;
import com.dcp.events.inventory.InventoryMessages.LineFailure;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Line validation, availability and lease rules with explicit timestamps (§4.4, §6.7, §6.7.1). */
class AvailabilityAndLeaseTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");

    @Test
    void linesMustBeWellFormedAndDistinct() {
        assertThat(Availability.validLines(List.of(new Line("A", 1), new Line("B", 10_000)))).isTrue();
        assertThat(Availability.validLines(List.of())).isFalse();
        assertThat(Availability.validLines(null)).isFalse();
        assertThat(Availability.validLines(List.of(new Line("A", 0)))).isFalse();
        assertThat(Availability.validLines(List.of(new Line("A", 10_001)))).isFalse();
        assertThat(Availability.validLines(List.of(new Line(" ", 1)))).isFalse();
        assertThat(Availability.validLines(List.of(new Line("A", 1), new Line("A", 2)))).isFalse();
        List<Line> tooMany = new ArrayList<>();
        for (int i = 0; i <= Availability.MAX_LINES; i++) {
            tooMany.add(new Line("S" + i, 1));
        }
        assertThat(Availability.validLines(tooMany)).isFalse();
    }

    @Test
    void linesAreProcessedInSkuOrder() {
        List<Line> lines = new ArrayList<>(List.of(new Line("C", 1), new Line("A", 1), new Line("B", 1)));
        Collections.shuffle(lines);
        assertThat(Availability.sorted(lines)).extracting(Line::sku).containsExactly("A", "B", "C");
    }

    @Test
    void availabilityIsCheckedForEveryLine() {
        Map<String, StockLevel> stock = Map.of("A", new StockLevel("A", 10, 8), "B", new StockLevel("B", 5, 0));
        assertThat(Availability.check(List.of(new Line("A", 2), new Line("B", 5)), stock)).isEmpty();

        List<LineFailure> failures = Availability.check(List.of(new Line("B", 6), new Line("A", 3)), stock);
        assertThat(failures).containsExactly(new LineFailure("A", 3, 2, Availability.INSUFFICIENT_STOCK),
                new LineFailure("B", 6, 5, Availability.INSUFFICIENT_STOCK));
        assertThat(Availability.reason(failures)).isEqualTo(Availability.INSUFFICIENT_STOCK);

        List<LineFailure> unknown = Availability.check(List.of(new Line("A", 1), new Line("Z", 1)), stock);
        assertThat(unknown).containsExactly(new LineFailure("Z", 1, 0, Availability.UNKNOWN_SKU));
        assertThat(Availability.reason(unknown)).isEqualTo(Availability.UNKNOWN_SKU);
    }

    @Test
    void leaseMustLieInTheFutureAndWithinTheMaximum() {
        Duration max = Duration.ofHours(1);
        assertThat(LeaseRules.validate(NOW.plusSeconds(1), NOW, max)).isEmpty();
        assertThat(LeaseRules.validate(NOW.plus(max), NOW, max)).isEmpty();
        assertThat(LeaseRules.validate(NOW, NOW, max)).contains(LeaseRules.INVALID_LEASE);
        assertThat(LeaseRules.validate(NOW.minusSeconds(1), NOW, max)).contains(LeaseRules.INVALID_LEASE);
        assertThat(LeaseRules.validate(NOW.plus(max).plusSeconds(1), NOW, max)).contains(LeaseRules.INVALID_LEASE);
        assertThat(LeaseRules.validate(null, NOW, max)).contains(LeaseRules.INVALID_LEASE);
    }
}
