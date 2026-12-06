package com.dcp.inventory.domain;

import com.dcp.events.inventory.InventoryMessages.Line;
import com.dcp.events.inventory.InventoryMessages.LineFailure;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Line validation and the all-or-nothing availability check of the reservation algorithm (§4.4). */
public final class Availability {

    public static final String UNKNOWN_SKU = "UNKNOWN_SKU";
    public static final String INSUFFICIENT_STOCK = "INSUFFICIENT_STOCK";
    public static final int MAX_LINES = 100;
    public static final int MAX_QUANTITY = 10_000;

    private Availability() {
    }

    /** Whether the lines are well formed: 1..100 lines, distinct non-blank SKUs, quantities 1..10000. */
    public static boolean validLines(List<Line> lines) {
        if (lines == null || lines.isEmpty() || lines.size() > MAX_LINES) {
            return false;
        }
        Set<String> skus = new HashSet<>();
        for (Line line : lines) {
            if (line == null || line.sku() == null || line.sku().isBlank() || line.sku().length() > 64
                    || line.quantity() < 1 || line.quantity() > MAX_QUANTITY || !skus.add(line.sku())) {
                return false;
            }
        }
        return true;
    }

    /** Lines in deterministic lock order (by SKU). */
    public static List<Line> sorted(List<Line> lines) {
        return lines.stream().sorted(Comparator.comparing(Line::sku)).toList();
    }

    /** The failing lines; empty means every line can be reserved. */
    public static List<LineFailure> check(List<Line> lines, Map<String, StockLevel> stock) {
        List<LineFailure> failures = new ArrayList<>();
        for (Line line : sorted(lines)) {
            StockLevel level = stock.get(line.sku());
            if (level == null) {
                failures.add(new LineFailure(line.sku(), line.quantity(), 0, UNKNOWN_SKU));
            } else if (level.available() < line.quantity()) {
                failures.add(new LineFailure(line.sku(), line.quantity(), level.available(), INSUFFICIENT_STOCK));
            }
        }
        return failures;
    }

    /** UNKNOWN_SKU if any line names an unknown SKU, otherwise INSUFFICIENT_STOCK. */
    public static String reason(List<LineFailure> failures) {
        return failures.stream().anyMatch(f -> UNKNOWN_SKU.equals(f.reason())) ? UNKNOWN_SKU : INSUFFICIENT_STOCK;
    }
}
