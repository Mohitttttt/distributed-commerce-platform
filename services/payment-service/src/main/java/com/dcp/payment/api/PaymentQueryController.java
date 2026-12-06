package com.dcp.payment.api;

import com.dcp.events.payment.PaymentMessages.PaymentSnapshot;
import com.dcp.payment.command.PaymentCommandService;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Payment lookups (PROJECT_SPEC.md §4.6, §6.8): accepted generation, payment state and version, and
 * the recent operation receipts. An order Payment has never seen has generation 0 and no payment.
 * The internal query needs a service token with {@code payment.payments.read} and is never routed by
 * the gateway; the admin query returns the same document to an ADMIN user.
 */
@RestController
public class PaymentQueryController {

    private final PaymentCommandService commands;

    public PaymentQueryController(PaymentCommandService commands) {
        this.commands = commands;
    }

    @GetMapping("/internal/v1/payments")
    @Transactional(readOnly = true)
    public PaymentSnapshot internal(@RequestParam UUID orderId) {
        return commands.snapshot(orderId);
    }

    @GetMapping("/api/v1/payments")
    @Transactional(readOnly = true)
    public PaymentSnapshot admin(@RequestParam UUID orderId) {
        return commands.snapshot(orderId);
    }
}
