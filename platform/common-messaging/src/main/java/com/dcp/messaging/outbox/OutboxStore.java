package com.dcp.messaging.outbox;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The outbox's database side (PROJECT_SPEC.md §7.3). Every method is its own short transaction;
 * none is ever open while the relay talks to the broker. All deadlines use database time.
 */
public class OutboxStore {

    /**
     * Claims the oldest eligible rows. A row is eligible when it is unpublished, due, not under a
     * live claim, and is the <em>oldest unpublished row of its aggregate</em>: a later row waits
     * until every earlier one is published, which gives per-aggregate ordering across any number of
     * relays. {@code SKIP LOCKED} lets concurrent relays claim disjoint sets; a row being claimed
     * by another relay is still unpublished, so its successors stay ineligible.
     */
    private static final String CLAIM = """
            WITH eligible AS (
                SELECT o.id
                FROM outbox_message o
                WHERE o.published_at IS NULL
                  AND o.next_attempt_at <= now()
                  AND (o.claim_expires_at IS NULL OR o.claim_expires_at <= now())
                  AND NOT EXISTS (
                      SELECT 1 FROM outbox_message e
                      WHERE e.aggregate_type = o.aggregate_type
                        AND e.aggregate_id = o.aggregate_id
                        AND e.published_at IS NULL
                        AND e.seq < o.seq)
                ORDER BY o.seq
                LIMIT ?
                FOR UPDATE OF o SKIP LOCKED)
            UPDATE outbox_message m
            SET claim_token = ?, claimed_by = ?, claim_expires_at = now() + make_interval(secs => ?)
            FROM eligible
            WHERE m.id = eligible.id
            RETURNING m.id, m.seq, m.exchange, m.routing_key, m.message_type, m.payload::text, m.headers::text
            """;

    private static final String MARK_PUBLISHED = """
            UPDATE outbox_message
            SET published_at = now(), last_error = ?, claim_token = NULL, claimed_by = NULL, claim_expires_at = NULL
            WHERE id = ? AND claim_token = ?
            """;

    private static final String MARK_FAILED = """
            UPDATE outbox_message
            SET attempts = attempts + 1,
                last_error = left(?, 1000),
                next_attempt_at = now() + make_interval(secs => least(? * power(2, least(attempts, 30)), ?)),
                claim_token = NULL, claimed_by = NULL, claim_expires_at = NULL
            WHERE id = ? AND claim_token = ?
            """;

    private static final String PURGE = """
            DELETE FROM outbox_message
            WHERE id IN (SELECT id FROM outbox_message
                         WHERE published_at < now() - make_interval(secs => ?)
                         LIMIT ?)
            """;

    private static final TypeReference<Map<String, Object>> HEADERS = new TypeReference<>() { };

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final JsonMapper json;
    private final OutboxProperties properties;

    public OutboxStore(JdbcTemplate jdbc, TransactionTemplate transactions, JsonMapper json,
                       OutboxProperties properties) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.json = json;
        this.properties = properties;
    }

    public List<ClaimedMessage> claim() {
        UUID token = UUID.randomUUID();
        List<ClaimedMessage> claimed = transactions.execute(status -> jdbc.query(CLAIM,
                (rs, row) -> new ClaimedMessage(rs.getObject(1, UUID.class), rs.getLong(2), token, rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6).getBytes(StandardCharsets.UTF_8),
                        json.readValue(rs.getString(7), HEADERS)),
                properties.batchSize(), token, properties.relayId(), seconds(properties.claimTtl())));
        return claimed == null ? List.of() : claimed.stream()
                .sorted((a, b) -> Long.compare(a.seq(), b.seq())).toList();
    }

    /** Completes rows still held under this claim; returns how many were (a stale claim matches none). */
    public int markPublished(List<ClaimedMessage> messages, String note) {
        if (messages.isEmpty()) {
            return 0;
        }
        return sum(transactions.execute(status -> jdbc.batchUpdate(MARK_PUBLISHED, messages, messages.size(),
                (ps, m) -> {
                    ps.setString(1, note);
                    ps.setObject(2, m.id());
                    ps.setObject(3, m.claimToken());
                })));
    }

    public int markFailed(ClaimedMessage message, String error) {
        Integer updated = transactions.execute(status -> jdbc.update(MARK_FAILED, error,
                seconds(properties.backoffBase()), seconds(properties.backoffMax()), message.id(),
                message.claimToken()));
        return updated == null ? 0 : updated;
    }

    /** Deletes published rows past retention in bounded chunks; returns the number deleted. */
    public int purgePublished() {
        int total = 0;
        int deleted;
        do {
            Integer chunk = transactions.execute(status -> jdbc.update(PURGE, seconds(properties.retention()), 1000));
            deleted = chunk == null ? 0 : chunk;
            total += deleted;
        } while (deleted == 1000);
        return total;
    }

    private static double seconds(java.time.Duration duration) {
        return duration.toMillis() / 1000.0;
    }

    private static int sum(int[][] counts) {
        int total = 0;
        if (counts != null) {
            for (int[] batch : counts) {
                for (int count : batch) {
                    total += Math.max(count, 0);
                }
            }
        }
        return total;
    }
}
