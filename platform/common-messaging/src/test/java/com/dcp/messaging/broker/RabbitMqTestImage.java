package com.dcp.messaging.broker;

/**
 * The broker image used by integration tests. It must be identical (tag and digest) to the image
 * pinned in infra/docker/docker-compose.yml; {@link PinnedRabbitMqImageTest} enforces this.
 */
final class RabbitMqTestImage {

    static final String IMAGE =
            "rabbitmq:4.4.1-management-alpine@sha256:74a59d9520d8b80f11871ba942e8a63645050b6500b5b74c22475c91ac4ad089";

    private RabbitMqTestImage() {
    }
}
