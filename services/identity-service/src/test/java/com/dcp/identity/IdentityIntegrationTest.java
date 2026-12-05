package com.dcp.identity;

import com.dcp.test.SharedContainers;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;

/** Identity against the shared Valkey container (password-protected, as in Compose). */
public abstract class IdentityIntegrationTest extends AbstractIdentityIT {

    @DynamicPropertySource
    static void valkey(DynamicPropertyRegistry registry) {
        GenericContainer<?> valkey = SharedContainers.valkey();
        registry.add("spring.data.redis.host", valkey::getHost);
        registry.add("spring.data.redis.port", () -> valkey.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> SharedContainers.VALKEY_PASSWORD);
    }
}
