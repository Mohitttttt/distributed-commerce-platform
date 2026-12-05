package com.dcp.messaging.broker;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Keeps Testcontainers and Compose on the same RabbitMQ image (AGENTS.md §7: same versions). */
class PinnedRabbitMqImageTest {

    @Test
    void integrationTestsUseTheImagePinnedInCompose() throws IOException {
        List<String> composeImages = Files.readAllLines(RepositoryFiles.composeFile()).stream()
                .map(String::strip)
                .filter(line -> line.startsWith("image: rabbitmq:"))
                .map(line -> line.substring("image: ".length()).strip())
                .toList();

        assertThat(composeImages).containsExactly(RabbitMqTestImage.IMAGE);
        assertThat(RabbitMqTestImage.IMAGE).contains("@sha256:");
    }
}
