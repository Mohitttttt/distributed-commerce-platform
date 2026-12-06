package com.dcp.inventory;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.events.inventory.InventoryMessages.InventoryCommitFailed;
import com.dcp.events.inventory.InventoryMessages.Line;
import com.dcp.events.inventory.InventoryMessages.OrderFenced;
import com.dcp.inventory.command.Reply;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The concurrency guarantees of PROJECT_SPEC.md §4.4 and §12: R1 (no oversell), deadlock-free
 * multi-line reservations, the commit-vs-sweeper race (§6.5) and the stale-command/fence race
 * (F36, R12). Commands run concurrently on real PostgreSQL transactions; every task starts at the
 * same latch.
 */
class InventoryConcurrencyIT extends AbstractInventoryIT {

    private static final int THREADS = 16;

    @Autowired
    private DataSource dataSource;

    private ExecutorService pool;

    @BeforeEach
    void pool() {
        pool = Executors.newFixedThreadPool(THREADS);
    }

    @AfterEach
    void shutdown() {
        pool.shutdownNow();
    }

    @Test
    void r1ExactlyTheStockIsReservedUnderConcurrentOrders() throws Exception {
        int stock = 20;
        int orders = 80;
        String sku = stock(stock);
        Instant lease = leaseInSeconds(600);
        List<Saga> sagas = new ArrayList<>();
        for (int i = 0; i < orders; i++) {
            sagas.add(placement());
        }

        List<Reply> replies = runConcurrently(sagas.stream()
                .<Callable<Reply>>map(saga -> () -> saga.reserve(lease, new Line(sku, 1)).orElseThrow()).toList());

        assertThat(replies.stream().filter(r -> r.type().equals("InventoryReserved"))).hasSize(stock);
        assertThat(replies.stream().filter(r -> r.type().equals("InventoryReservationFailed"))).hasSize(orders - stock);
        assertThat(reserved(sku)).isEqualTo(stock);
        assertThat(onHand(sku)).isEqualTo(stock);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation r JOIN reservation_line l "
                + "ON l.reservation_id = r.id WHERE l.sku = ? AND r.status = 'RESERVED'", Integer.class, sku))
                .isEqualTo(stock);
    }

    @Test
    void multiLineReservationsInAnyLineOrderNeverDeadlockOrOversell() throws Exception {
        List<String> skus = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            skus.add(stock(12));
        }
        Instant lease = leaseInSeconds(600);
        List<Callable<Reply>> tasks = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            Saga saga = placement();
            List<String> chosen = new ArrayList<>(skus);
            Collections.shuffle(chosen);
            List<Line> lines = chosen.subList(0, 3).stream()
                    .map(sku -> new Line(sku, 1 + ThreadLocalRandom.current().nextInt(3))).toList();
            tasks.add(() -> saga.reserve("reserve", lease, lines).orElseThrow());
        }

        List<Reply> replies = runConcurrently(tasks); // a deadlock would surface as an exception here

        assertThat(replies).allMatch(r -> r.type().startsWith("InventoryReserv"));
        for (String sku : skus) {
            int reservedByReservations = jdbc.queryForObject("SELECT coalesce(sum(l.quantity), 0) FROM reservation r "
                    + "JOIN reservation_line l ON l.reservation_id = r.id WHERE l.sku = ? AND r.status = 'RESERVED'",
                    Integer.class, sku);
            assertThat(reserved(sku)).isEqualTo(reservedByReservations).isLessThanOrEqualTo(onHand(sku));
        }
    }

    @Test
    void theSweeperExpiresADueReservationAndALaterCommitFails() {
        String sku = stock(2);
        Saga saga = placement();
        saga.reserve(leaseInSeconds(600), new Line(sku, 2));
        leasePassed(saga.orderId);

        assertThat(sweeper.sweep()).isGreaterThanOrEqualTo(1);
        assertThat(reservationStatus(saga.orderId)).contains("EXPIRED");
        assertThat(reserved(sku)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_message WHERE aggregate_id = ? "
                + "AND message_type = 'InventoryReservationExpired'", Integer.class, saga.orderId.toString()))
                .isEqualTo(1);

        assertThat(saga.commit().orElseThrow().payloadAs(InventoryCommitFailed.class).reason())
                .isEqualTo("RESERVATION_EXPIRED");
        assertThat(reserved(sku)).as("units are returned once").isZero();
        assertThat(onHand(sku)).isEqualTo(2);
    }

    @Test
    void aCommitBeforeTheLeasePassesIsNotUndoneByTheSweeper() {
        String sku = stock(2);
        Saga saga = placement();
        saga.reserve(leaseInSeconds(600), new Line(sku, 2));
        assertThat(saga.commit().orElseThrow().type()).isEqualTo("InventoryCommitted");
        leasePassed(saga.orderId);

        sweeper.sweep();

        assertThat(reservationStatus(saga.orderId)).contains("COMMITTED");
        assertThat(onHand(sku)).isZero();
        assertThat(reserved(sku)).isZero();
    }

    @Test
    void aReservationLockedByACommitIsSkippedByTheSweeper() throws Exception {
        String sku = stock(1);
        Saga saga = placement();
        saga.reserve(leaseInSeconds(600), new Line(sku, 1));
        leasePassed(saga.orderId);

        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (var lock = holder.prepareStatement("SELECT id FROM reservation WHERE order_id = ? FOR UPDATE")) {
                lock.setObject(1, saga.orderId);
                lock.executeQuery();
            }
            assertThat(pool.submit(() -> sweeper.sweepOnce()).get(10, TimeUnit.SECONDS))
                    .as("SKIP LOCKED: the locked reservation is not waited for").isZero();
            holder.rollback();
        }
        assertThat(reservationStatus(saga.orderId)).contains("RESERVED");
        assertThat(sweeper.sweep()).isEqualTo(1);
        assertThat(reservationStatus(saga.orderId)).contains("EXPIRED");
    }

    @Test
    void concurrentCommitsAndSweepsReturnEachExpiredReservationExactlyOnce() throws Exception {
        String sku = stock(30);
        Instant lease = leaseInSeconds(600);
        List<Saga> sagas = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            Saga saga = placement();
            saga.reserve(lease, new Line(sku, 1));
            leasePassed(saga.orderId);
            sagas.add(saga);
        }
        List<Callable<Object>> tasks = new ArrayList<>();
        sagas.forEach(saga -> tasks.add(() -> saga.commit().orElseThrow()));
        for (int i = 0; i < 4; i++) {
            tasks.add(() -> sweeper.sweepOnce());
        }

        List<Object> results = runConcurrently(tasks);

        assertThat(results.stream().filter(Reply.class::isInstance).map(Reply.class::cast))
                .hasSize(30).allMatch(r -> "RESERVATION_EXPIRED".equals(
                        r.payloadAs(InventoryCommitFailed.class).reason()));
        assertThat(reserved(sku)).isZero();
        assertThat(onHand(sku)).isEqualTo(30);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM stock_movement WHERE sku = ? AND kind = 'EXPIRE'",
                Integer.class, sku)).as("one expiry per reservation").isEqualTo(30);
    }

    /**
     * F36 / R12: a generation-1 reservation races the generation-2 fence. Either the reservation
     * commits first and the fence snapshot contains it, or the fence commits first and the
     * reservation is rejected as stale. Never a reservation the successor's snapshot did not see.
     */
    @Test
    void anOldGenerationCommandEitherPrecedesTheFenceOrIsRejected() throws Exception {
        String sku = stock(1000);
        Instant lease = leaseInSeconds(600);
        int orders = 40;
        List<Saga> placements = new ArrayList<>();
        List<Saga> successors = new ArrayList<>();
        List<Callable<Reply>> tasks = new ArrayList<>();
        for (int i = 0; i < orders; i++) {
            Saga placement = placement();
            Saga successor = new Saga(placement.orderId, 2);
            placements.add(placement);
            successors.add(successor);
            tasks.add(() -> placement.reserve(lease, new Line(sku, 1)).orElseThrow());
            tasks.add(successor::fence);
        }

        List<Reply> replies = runConcurrently(tasks);

        int reservedBeforeFence = 0;
        for (int i = 0; i < orders; i++) {
            Reply reserve = replies.get(2 * i);
            OrderFenced fenced = replies.get(2 * i + 1).payloadAs(OrderFenced.class);
            assertThat(fenced.acceptedGeneration()).isEqualTo(2);
            Optional<String> status = reservationStatus(placements.get(i).orderId);
            if (reserve.type().equals("InventoryReserved")) {
                reservedBeforeFence++;
                assertThat(fenced.snapshot().reservation()).as("the fence saw the earlier effect").isNotNull();
                assertThat(status).contains("RESERVED");
            } else {
                assertThat(reserve.type()).isEqualTo("StaleSagaCommandRejected");
                assertThat(fenced.snapshot().reservation()).isNull();
                assertThat(status).as("no effect after the fence").isEmpty();
            }
            assertThat(placements.get(i).commit().orElseThrow().type())
                    .as("the old saga can no longer act").isEqualTo("StaleSagaCommandRejected");
        }
        assertThat(reserved(sku)).isEqualTo(reservedBeforeFence);
    }

    private <T> List<T> runConcurrently(List<? extends Callable<? extends T>> tasks) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<? extends T>> futures = new ArrayList<>();
        for (Callable<? extends T> task : tasks) {
            futures.add(pool.submit(() -> {
                start.await();
                return task.call();
            }));
        }
        start.countDown();
        List<T> results = new ArrayList<>();
        for (Future<? extends T> future : futures) {
            results.add(future.get(60, TimeUnit.SECONDS));
        }
        return results;
    }

}
