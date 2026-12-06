package com.dcp.notification.notification;

import com.dcp.notification.domain.Draft;
import com.dcp.notification.domain.NotificationType.Channel;
import com.dcp.notification.domain.NotificationType.Status;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

/** Notifications and recipient addresses (notification_db). */
@Repository
public class NotificationRepository {

    private final JdbcTemplate jdbc;
    private final JsonMapper json;

    public NotificationRepository(JdbcTemplate jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** An attempt about to be made: the notification as stored, with its attempt already counted. */
    public record Attempt(UUID id, Channel channel, String recipient, String subject, String body, int attempts) {
    }

    /** What {@link #claim} found. */
    public enum ClaimOutcome { CLAIMED, ALREADY_SENT, ALREADY_FAILED, BUSY }

    /** The outcome of a claim; {@code attempt} is present only when {@code CLAIMED}. */
    public record Claim(ClaimOutcome outcome, Attempt attempt) {
    }

    /**
     * Creates the notification for this source event if it does not exist, then claims it for one
     * delivery attempt until now + {@code lease} and counts the attempt. Only a {@code PENDING}
     * notification that nobody holds can be claimed, so two concurrent deliveries of one event never
     * both send it; the other one sees {@code BUSY}.
     */
    public Claim claim(UUID id, UUID sourceEventId, String sourceType, Draft draft, Channel channel,
                       String recipient, java.time.Duration lease) {
        jdbc.update("""
                INSERT INTO notification (id, user_id, audience, type, channel, recipient, status, subject, body,
                                          payload, source_event_id, source_type)
                VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?, ?, ?::jsonb, ?, ?)
                ON CONFLICT (source_event_id) DO NOTHING
                """, id, draft.userId(), draft.type().audience().name(), draft.type().name(), channel.name(),
                recipient, draft.subject(), draft.body(), json.writeValueAsString(draft.facts()), sourceEventId,
                sourceType);
        Optional<Attempt> claimed = jdbc.query("""
                UPDATE notification SET attempts = attempts + 1,
                                        claimed_until = now() + make_interval(secs => ?)
                WHERE source_event_id = ? AND status = 'PENDING'
                  AND (claimed_until IS NULL OR claimed_until < now())
                RETURNING id, channel, recipient, subject, body, attempts
                """, (rs, n) -> new Attempt(rs.getObject("id", UUID.class), Channel.valueOf(rs.getString("channel")),
                rs.getString("recipient"), rs.getString("subject"), rs.getString("body"), rs.getInt("attempts")),
                lease.toMillis() / 1000.0, sourceEventId).stream().findFirst();
        if (claimed.isPresent()) {
            return new Claim(ClaimOutcome.CLAIMED, claimed.get());
        }
        String status = jdbc.queryForObject("SELECT status FROM notification WHERE source_event_id = ?",
                String.class, sourceEventId);
        return new Claim(switch (Status.valueOf(status)) {
            case SENT -> ClaimOutcome.ALREADY_SENT;
            case FAILED -> ClaimOutcome.ALREADY_FAILED;
            case PENDING -> ClaimOutcome.BUSY;
        }, null);
    }

    /** Records a successful delivery and releases the claim. */
    public void sent(UUID id) {
        jdbc.update("""
                UPDATE notification SET status = 'SENT', sent_at = now(), last_error = NULL, claimed_until = NULL
                WHERE id = ? AND status = 'PENDING'
                """, id);
    }

    /** Records a failed attempt and releases the claim; {@code last} marks the notification FAILED. */
    public void failed(UUID id, String error, boolean last) {
        jdbc.update("""
                UPDATE notification SET status = ?, last_error = ?, claimed_until = NULL
                WHERE id = ? AND status = 'PENDING'
                """, last ? Status.FAILED.name() : Status.PENDING.name(),
                error == null ? null : error.substring(0, Math.min(error.length(), 500)), id);
    }

    // ---- recipients ---------------------------------------------------------------------------

    /** The first registration for a user wins; identity never re-registers an id. */
    public void saveRecipient(UUID userId, String email, UUID sourceEventId, Instant registeredAt) {
        jdbc.update("INSERT INTO recipient (user_id, email, source_event_id, registered_at) VALUES (?, ?, ?, ?) "
                + "ON CONFLICT (user_id) DO NOTHING", userId, email, sourceEventId,
                java.sql.Timestamp.from(registeredAt));
    }

    public Optional<String> recipientEmail(UUID userId) {
        return jdbc.queryForList("SELECT email FROM recipient WHERE user_id = ?", String.class, userId).stream()
                .findFirst();
    }

    // ---- queries ------------------------------------------------------------------------------

    public record View(UUID id, String type, String channel, String status, String subject, String body,
                       int attempts, Instant createdAt, Instant sentAt) {
    }

    public List<View> ofUser(UUID userId, int limit) {
        return jdbc.query("""
                SELECT id, type, channel, status, subject, body, attempts, created_at, sent_at FROM notification
                WHERE user_id = ? ORDER BY created_at DESC, id DESC LIMIT ?
                """, NotificationRepository::view, userId, limit);
    }

    private static View view(ResultSet rs, int n) throws SQLException {
        java.sql.Timestamp sent = rs.getTimestamp("sent_at");
        return new View(rs.getObject("id", UUID.class), rs.getString("type"), rs.getString("channel"),
                rs.getString("status"), rs.getString("subject"), rs.getString("body"), rs.getInt("attempts"),
                rs.getTimestamp("created_at").toInstant(), sent == null ? null : sent.toInstant());
    }
}
