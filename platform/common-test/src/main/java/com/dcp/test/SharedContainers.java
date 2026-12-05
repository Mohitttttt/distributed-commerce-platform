package com.dcp.test;

import java.time.Duration;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Singleton Testcontainers (AGENTS.md §7) on the same pinned images as
 * {@code infra/docker/docker-compose.yml}, with the same memory limits, so a test JVM starts each
 * store at most once and never exceeds the Compose budget. Ryuk removes them when the JVM exits.
 */
public final class SharedContainers {

    public static final String POSTGRES_IMAGE =
            "postgres:18.7-alpine3.24@sha256:0115267ab5a509022df9319c77be365cef335adb71556c75f60f5360ee247e71";
    public static final String VALKEY_IMAGE =
            "valkey/valkey:9.2.1-alpine3.24@sha256:89a978dab433c98ba6dfcd06cb94a8adb57ccc465306d35e4e03bd3ce5083b66";

    /** Test-only password; Valkey runs with {@code requirepass} exactly as in Compose. */
    public static final String VALKEY_PASSWORD = "test-valkey-password";

    private static final long MIB = 1024L * 1024L;
    private static PostgreSQLContainer postgres;
    private static GenericContainer<?> valkey;

    private SharedContainers() {
    }

    public static synchronized PostgreSQLContainer postgres() {
        if (postgres == null) {
            PostgreSQLContainer container = new PostgreSQLContainer(
                    DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))
                    .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                            .withMemory(384 * MIB).withMemorySwap(384 * MIB));
            container.start();
            postgres = container;
        }
        return postgres;
    }

    public static synchronized GenericContainer<?> valkey() {
        if (valkey == null) {
            GenericContainer<?> container = new GenericContainer<>(DockerImageName.parse(VALKEY_IMAGE))
                    .withExposedPorts(6379)
                    // Same server settings as infra/docker/docker-compose.yml.
                    .withCommand("valkey-server", "--requirepass", VALKEY_PASSWORD, "--maxmemory", "40mb",
                            "--maxmemory-policy", "allkeys-lru", "--save", "", "--appendonly", "no")
                    .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                            .withMemory(64 * MIB).withMemorySwap(64 * MIB))
                    .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(1)));
            container.start();
            valkey = container;
        }
        return valkey;
    }
}
