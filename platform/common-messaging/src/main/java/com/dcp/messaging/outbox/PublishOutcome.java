package com.dcp.messaging.outbox;

/** What the broker told us about one publish (PROJECT_SPEC.md §7.3, stage 2). */
public sealed interface PublishOutcome {

    /** Positive confirm and routed to at least one queue. */
    record Routed() implements PublishOutcome {
    }

    /** Positive confirm, but returned by the mandatory flag: no binding matched. */
    record Unroutable(String reason) implements PublishOutcome {
    }

    /** Definitely not accepted (negative confirm, or refused before it was written). Retry with backoff. */
    record Failed(String reason) implements PublishOutcome {
    }

    /** Unknown whether the broker accepted it (no confirm in time, connection lost). Leave the claim to expire. */
    record Ambiguous(String reason) implements PublishOutcome {
    }
}
