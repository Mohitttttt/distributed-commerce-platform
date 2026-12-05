package com.dcp.identity.config;

import com.dcp.identity.throttle.LocalSlidingWindowLimiter;
import com.dcp.identity.throttle.LoginThrottle;
import com.dcp.identity.throttle.RedisSlidingWindowLimiter;
import com.dcp.identity.token.application.SigningKeys;
import com.dcp.identity.user.domain.PasswordPolicy;
import com.dcp.web.security.DcpSecurityProperties;
import com.dcp.web.security.DcpTokenValidators;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

@Configuration(proxyBeanMethods = false)
public class IdentityConfig {

    @Bean
    SigningKeys signingKeys(IdentityProperties properties) {
        return SigningKeys.load(properties.signing());
    }

    @Bean
    PasswordEncoder passwordEncoder(IdentityProperties properties) {
        return new BCryptPasswordEncoder(properties.bcryptStrength());
    }

    @Bean
    PasswordPolicy passwordPolicy() {
        return PasswordPolicy.withBundledList();
    }

    /**
     * Identity verifies its own tokens with its local public keys (active and previous), applying
     * the same validators as every other service.
     */
    @Bean
    JwtDecoder jwtDecoder(SigningKeys keys, DcpSecurityProperties securityProperties) {
        DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
        processor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256,
                new ImmutableJWKSet<>(keys.publicJwkSet())));
        processor.setJWTClaimsSetVerifier((claims, context) -> { });
        NimbusJwtDecoder decoder = new NimbusJwtDecoder(processor);
        decoder.setJwtValidator(DcpTokenValidators.forService(securityProperties));
        return decoder;
    }

    @Bean
    LoginThrottle loginThrottle(StringRedisTemplate redis, IdentityProperties properties, Clock clock,
                                MeterRegistry meters) {
        return new LoginThrottle(
                new RedisSlidingWindowLimiter(redis, "dcp:identity:throttle:"),
                new LocalSlidingWindowLimiter(clock, properties.throttle().fallbackMaxTrackedClients()),
                properties.throttle(), clock, meters);
    }
}
