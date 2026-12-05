package com.dcp.identity.auth.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.Immutable;

/** Append-only audit row (a database trigger rejects updates and deletes). */
@Entity
@Immutable
@Table(name = "login_attempts")
public class LoginAttempt {

    @Id
    private UUID id;

    @Column(name = "user_id")
    private UUID userId;

    @Column(name = "client_ip", nullable = false, length = 45)
    private String clientIp;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private LoginOutcome outcome;

    @Column(name = "occurred_at", insertable = false, updatable = false)
    private Instant occurredAt;

    protected LoginAttempt() {
    }

    public LoginAttempt(UUID id, UUID userId, String clientIp, LoginOutcome outcome) {
        this.id = id;
        this.userId = userId;
        this.clientIp = clientIp;
        this.outcome = outcome;
    }

    public UUID id() {
        return id;
    }

    public UUID userId() {
        return userId;
    }

    public LoginOutcome outcome() {
        return outcome;
    }
}
