package com.dcp.messaging.broker;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Locates the committed infrastructure files that the broker tests verify, so the tests always
 * exercise the real configuration rather than a copy.
 */
final class RepositoryFiles {

    private RepositoryFiles() {
    }

    static Path repositoryRoot() {
        Path candidate = Path.of("").toAbsolutePath();
        while (candidate != null) {
            if (Files.isRegularFile(candidate.resolve("mvnw"))
                    && Files.isDirectory(candidate.resolve("infra").resolve("docker"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        throw new IllegalStateException("Repository root (containing mvnw and infra/docker) not found");
    }

    static Path rabbitMqDirectory() {
        return repositoryRoot().resolve("infra").resolve("docker").resolve("rabbitmq");
    }

    static Path topologyFile() {
        return rabbitMqDirectory().resolve("topology.json");
    }

    static Path accessControlFile() {
        return rabbitMqDirectory().resolve("access-control.json");
    }

    static Path provisioningScript() {
        return rabbitMqDirectory().resolve("provision.sh");
    }

    static Path brokerConfigFile() {
        return rabbitMqDirectory().resolve("rabbitmq.conf");
    }

    static Path composeFile() {
        return repositoryRoot().resolve("infra").resolve("docker").resolve("docker-compose.yml");
    }
}
