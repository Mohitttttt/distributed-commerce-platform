package com.dcp.payment.config;

import com.dcp.web.security.DcpAuthorization;
import com.dcp.web.security.DcpJwtAuthenticationConverter;
import com.dcp.web.security.ProblemDetailsSecurityHandlers;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Payment endpoint rules (PROJECT_SPEC.md §4.6, §9): the payment lookup needs an ADMIN user; the
 * status query for reconciliation needs a service token for this service with
 * {@code payment.payments.read}. Anything else is denied.
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfig {

    public static final String PAYMENTS_READ_SCOPE = "payment.payments.read";

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, DcpAuthorization authorization,
                                            DcpJwtAuthenticationConverter converter,
                                            ProblemDetailsSecurityHandlers handlers) throws Exception {
        return http
                .csrf(csrf -> csrf.disable())
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers(HttpMethod.GET, "/internal/v1/payments")
                        .access(authorization.service(PAYMENTS_READ_SCOPE))
                        .requestMatchers(HttpMethod.GET, "/api/v1/payments").access(authorization.userWithRole("ADMIN"))
                        .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**",
                                "/actuator/info", "/actuator/prometheus").permitAll()
                        .requestMatchers(HttpMethod.GET, "/v3/api-docs", "/v3/api-docs/**").permitAll()
                        .requestMatchers("/error").permitAll()
                        .anyRequest().denyAll())
                .oauth2ResourceServer(server -> server
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(converter))
                        .authenticationEntryPoint(handlers)
                        .accessDeniedHandler(handlers))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(handlers)
                        .accessDeniedHandler(handlers))
                .build();
    }
}
