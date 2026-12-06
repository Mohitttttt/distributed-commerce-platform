package com.dcp.events;

/**
 * Binds a payload type to its wire identity: message type, schema version, exchange and routing
 * key (PROJECT_SPEC.md §7.1–§7.2). Routing keys must stay inside the producer's broker
 * permissions (infra/docker/rabbitmq/access-control.json).
 */
public record MessageContract<T>(String messageType, int schemaVersion, String exchange, String routingKey,
                                 Class<T> payloadType) {
}
