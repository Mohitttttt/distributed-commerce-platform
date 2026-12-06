package com.dcp.order.config;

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
 * Order endpoint rules (PROJECT_SPEC.md §4.5, §9): the order API needs a user token; ownership is
 * checked in the service (others get 404). Admin endpoints need the ADMIN role. Anything else is denied.
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfig {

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
                        .requestMatchers(HttpMethod.POST, "/api/v1/orders", "/api/v1/orders/*/cancel")
                        .access(authorization.user())
                        .requestMatchers(HttpMethod.GET, "/api/v1/orders", "/api/v1/orders/*")
                        .access(authorization.user())
                        // Refund succession and reconciliation operator actions (§4.5, §6.8.5).
                        .requestMatchers(HttpMethod.POST, "/api/v1/admin/orders/*/refund",
                                "/api/v1/admin/reconciliation-cases/*/actions")
                        .access(authorization.userWithRole("ADMIN"))
                        .requestMatchers(HttpMethod.GET, "/api/v1/admin/reconciliation-cases")
                        .access(authorization.userWithRole("ADMIN"))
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
