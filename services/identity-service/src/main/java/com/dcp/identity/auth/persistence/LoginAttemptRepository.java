package com.dcp.identity.auth.persistence;

import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LoginAttemptRepository extends JpaRepository<LoginAttempt, UUID> {

    long countByUserIdAndOutcome(UUID userId, LoginOutcome outcome);
}
