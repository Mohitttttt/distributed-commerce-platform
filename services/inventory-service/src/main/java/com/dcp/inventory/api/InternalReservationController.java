package com.dcp.inventory.api;

import com.dcp.events.inventory.InventoryMessages.InventorySnapshot;
import com.dcp.inventory.command.InventoryCommandService;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Status query for Order reconciliation (PROJECT_SPEC.md §4.4, §6.8): accepted generation,
 * reservation state and version, and the recent operation receipts. An order Inventory has never
 * seen has generation 0 and no reservation. Requires a service token with
 * {@code inventory.reservations.read}; never routed by the gateway.
 */
@RestController
public class InternalReservationController {

    private final InventoryCommandService commands;

    public InternalReservationController(InventoryCommandService commands) {
        this.commands = commands;
    }

    @GetMapping("/internal/v1/reservations")
    @Transactional(readOnly = true)
    public InventorySnapshot reservation(@RequestParam UUID orderId) {
        return commands.snapshot(orderId);
    }
}
