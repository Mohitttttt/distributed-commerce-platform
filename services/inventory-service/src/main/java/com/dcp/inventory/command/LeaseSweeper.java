package com.dcp.inventory.command;

import com.dcp.events.inventory.InventoryContracts;
import com.dcp.events.inventory.InventoryMessages.InventoryReservationExpired;
import com.dcp.events.inventory.InventoryMessages.Line;
import com.dcp.inventory.command.InventoryRepository.Reservation;
import com.dcp.inventory.config.InventoryProperties;
import com.dcp.messaging.outbox.OutboxWriter;
import com.dcp.web.id.UuidV7;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lease-expiry sweeper (PROJECT_SPEC.md §4.4, §6.5): moves RESERVED reservations whose lease has
 * passed by database time to EXPIRED in {@code FOR UPDATE SKIP LOCKED} batches, returns their
 * reserved units, and emits the informational {@code InventoryReservationExpired}.
 *
 * <p>Commit and sweeper serialize on the reservation row lock: a reservation locked by a commit is
 * skipped, and a commit waiting for a reservation the sweeper holds observes EXPIRED once it gets
 * the lock.
 */
@Component
public class LeaseSweeper {

    private final InventoryRepository repository;
    private final InventoryCommandService commands;
    private final OutboxWriter outbox;
    private final TransactionTemplate transactions;
    private final InventoryProperties properties;
    private final Clock clock;

    public LeaseSweeper(InventoryRepository repository, InventoryCommandService commands, OutboxWriter outbox,
                        TransactionTemplate transactions, InventoryProperties properties, Clock clock) {
        this.repository = repository;
        this.commands = commands;
        this.outbox = outbox;
        this.transactions = transactions;
        this.properties = properties;
        this.clock = clock;
    }

    /** Expires one batch in one transaction; returns how many reservations expired. */
    public int sweepOnce() {
        Integer expired = transactions.execute(status -> {
            List<Reservation> due = repository.lockDueForExpiry(properties.sweeper().batchSize());
            // Every stock row of the batch is changed in global SKU order, the order every other
            // transaction uses, so two sweepers (or a sweeper and a reservation) cannot deadlock.
            SortedMap<String, List<Map.Entry<Reservation, Integer>>> bySku = new TreeMap<>();
            for (Reservation reservation : due) {
                for (Line line : repository.lines(reservation.id())) {
                    bySku.computeIfAbsent(line.sku(), sku -> new ArrayList<>())
                            .add(Map.entry(reservation, line.quantity()));
                }
            }
            bySku.forEach((sku, entries) -> entries.forEach(entry -> repository.move(sku, "EXPIRE", 0,
                    -entry.getValue(), entry.getKey().orderId(), entry.getKey().id(), null)));
            for (Reservation reservation : due) {
                commands.markExpired(reservation);
                outbox.append(InventoryContracts.RESERVATION_EXPIRED, InventoryContracts.REPLY_AGGREGATE,
                        reservation.orderId().toString(), new InventoryReservationExpired(reservation.orderId(),
                                reservation.id(), reservation.acceptedGeneration(), reservation.leaseExpiresAt()),
                        UuidV7.generate(clock), null);
            }
            return due.size();
        });
        return expired == null ? 0 : expired;
    }

    /** All due reservations: repeats full batches. */
    public int sweep() {
        int total = 0;
        int batch;
        do {
            batch = sweepOnce();
            total += batch;
        } while (batch == properties.sweeper().batchSize());
        return total;
    }

}
