package com.dcp.messaging.broker;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Static consistency guard for the single-node quorum-queue memory configuration (PROJECT_SPEC.md
 * §7.5, §13). It ties the RabbitMQ container limit in Compose to the broker's memory watermark, Raft
 * WAL cap and message-size/byte limits, so a change to one cannot silently invalidate the others.
 *
 * <p><strong>This is arithmetic, not evidence that the broker fits its limit.</strong> The evidence is
 * gate G7 (ADR-0003): {@code docker stats} measured under the integration-test load.
 */
class RabbitMqResourceBudgetTest {

    private static final long MIB = 1024L * 1024L;
    private static final long EXPECTED_CONTAINER_LIMIT = 512 * MIB;
    private static final long EXPECTED_WATERMARK = 320 * MIB;
    private static final long EXPECTED_WAL_MAX = 32_000_000L;
    /** RabbitMQ guidance: allow 3-4x the WAL size in memory; the upper bound is used here. */
    private static final int WAL_MEMORY_FACTOR = 4;

    @Test
    void containerLimitWatermarkAndWalCapAreConsistent() throws IOException {
        long containerLimit = rabbitMqContainerLimit();
        long watermark = brokerSetting("vm_memory_high_watermark.absolute");
        long walMax = brokerSetting("raft.wal_max_size_bytes");

        assertThat(containerLimit).isEqualTo(EXPECTED_CONTAINER_LIMIT);
        assertThat(RabbitMqBroker.MEMORY_LIMIT_BYTES).as("integration-test broker limit").isEqualTo(containerLimit);
        assertThat(watermark).isEqualTo(EXPECTED_WATERMARK);
        assertThat(walMax).isEqualTo(EXPECTED_WAL_MAX);

        // Flow control must start well before the kernel OOM-kills the container: keep at least
        // ~35% of the limit for the Erlang VM's own overhead above the watermark.
        assertThat(watermark).isLessThanOrEqualTo(containerLimit * 65 / 100);
        // The in-memory WAL must fit well inside the watermark.
        assertThat(walMax * WAL_MEMORY_FACTOR).isLessThanOrEqualTo(watermark / 2);
    }

    @Test
    void messageSizeIsCappedSoByteLimitsStillHoldAUsefulBacklog() throws IOException {
        long maxMessageSize = brokerSetting("max_message_size");

        assertThat(maxMessageSize).isEqualTo(MessagingContract.MAX_MESSAGE_SIZE_BYTES);
        assertThat(MessagingContract.MAIN_QUEUE_MAX_LENGTH_BYTES / maxMessageSize).isGreaterThanOrEqualTo(256);
        assertThat(MessagingContract.DEAD_LETTER_QUEUE_MAX_LENGTH_BYTES / maxMessageSize).isGreaterThanOrEqualTo(128);
        long worstCaseQueuedBytes = MessagingContract.MAIN_QUEUES.size()
                * ((long) MessagingContract.MAIN_QUEUE_MAX_LENGTH_BYTES + MessagingContract.DEAD_LETTER_QUEUE_MAX_LENGTH_BYTES);
        assertThat(worstCaseQueuedBytes).as("PROJECT_SPEC.md §7.5: 240 MiB").isEqualTo(240L * MIB);
    }

    private static long rabbitMqContainerLimit() throws IOException {
        List<String> lines = Files.readAllLines(RepositoryFiles.composeFile());
        int start = indexOf(lines, "  rabbitmq:");
        int end = indexOf(lines, "  valkey:");
        Pattern memory = Pattern.compile("^\\s*memory:\\s*(\\d+)M\\b");
        List<Long> limits = lines.subList(start, end).stream()
                .map(memory::matcher)
                .filter(Matcher::find)
                .map(matcher -> Long.parseLong(matcher.group(1)) * MIB)
                .toList();
        assertThat(limits).as("memory limits in the rabbitmq service").hasSize(1);
        return limits.get(0);
    }

    private static long brokerSetting(String key) throws IOException {
        Pattern setting = Pattern.compile("^" + Pattern.quote(key) + "\\s*=\\s*(\\d+)(MiB)?\\s*$");
        List<Long> values = Files.readAllLines(RepositoryFiles.brokerConfigFile()).stream()
                .map(setting::matcher)
                .filter(Matcher::matches)
                .map(matcher -> Long.parseLong(matcher.group(1)) * (matcher.group(2) == null ? 1 : MIB))
                .toList();
        assertThat(values).as(key + " in rabbitmq.conf").hasSize(1);
        return values.get(0);
    }

    private static int indexOf(List<String> lines, String line) {
        int index = lines.indexOf(line);
        assertThat(index).as("line '" + line + "' in docker-compose.yml").isNotNegative();
        return index;
    }
}
