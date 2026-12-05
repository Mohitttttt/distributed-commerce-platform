package com.dcp.web.config;

import com.dcp.web.correlation.CorrelationIdFilter;
import com.dcp.web.error.ProblemDetailsAdvice;
import com.dcp.web.security.DcpAuthorization;
import com.dcp.web.security.DcpJwtAuthenticationConverter;
import com.dcp.web.security.DcpSecurityProperties;
import com.dcp.web.security.DcpTokenValidators;
import com.dcp.web.security.ProblemDetailsSecurityHandlers;
import com.dcp.web.serviceauth.ServiceTokenClient;
import java.time.Clock;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wires the shared web plumbing into every servlet service: correlation IDs, RFC 9457 errors,
 * problem-format 401/403 handlers, token validation against Identity's JWKS, and (when this
 * service has client credentials) the service-token client. Each service still declares its own
 * {@code SecurityFilterChain}, using {@link DcpAuthorization} for its endpoint rules.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableConfigurationProperties(DcpSecurityProperties.class)
@Import(ProblemDetailsAdvice.class)
public class DcpWebAutoConfiguration {

    @Bean
    FilterRegistrationBean<CorrelationIdFilter> correlationIdFilter() {
        FilterRegistrationBean<CorrelationIdFilter> registration = new FilterRegistrationBean<>(new CorrelationIdFilter());
        // Before Spring Security, so that 401/403 responses carry the correlation ID too.
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    @Bean
    @ConditionalOnMissingBean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    @ConditionalOnMissingBean
    ProblemDetailsSecurityHandlers problemDetailsSecurityHandlers(JsonMapper jsonMapper) {
        return new ProblemDetailsSecurityHandlers(jsonMapper);
    }

    @Bean
    @ConditionalOnMissingBean
    DcpJwtAuthenticationConverter dcpJwtAuthenticationConverter() {
        return new DcpJwtAuthenticationConverter();
    }

    @Bean
    @ConditionalOnMissingBean
    DcpAuthorization dcpAuthorization(DcpSecurityProperties properties) {
        return new DcpAuthorization(properties);
    }

    /** Services verify tokens with Identity's published keys; Identity provides its own decoder. */
    @Bean
    @ConditionalOnMissingBean(JwtDecoder.class)
    @ConditionalOnProperty("dcp.security.jwk-set-uri")
    JwtDecoder dcpJwtDecoder(DcpSecurityProperties properties) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(properties.jwkSetUri()).build();
        decoder.setJwtValidator(DcpTokenValidators.forService(properties));
        return decoder;
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty("dcp.security.service-client.client-id")
    ServiceTokenClient serviceTokenClient(DcpSecurityProperties properties, RestClient.Builder builder,
                                          Clock clock) {
        DcpSecurityProperties.ServiceClient client = properties.serviceClient();
        return new ServiceTokenClient(builder.clone(), client.tokenUri(), client.clientId(), client.clientSecret(),
                clock);
    }
}
