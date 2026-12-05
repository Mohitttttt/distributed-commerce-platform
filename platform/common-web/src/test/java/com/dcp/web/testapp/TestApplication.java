package com.dcp.web.testapp;

import com.dcp.test.TestTokens;
import com.dcp.web.error.ApiException;
import com.dcp.web.security.DcpAuthorization;
import com.dcp.web.security.DcpJwtAuthenticationConverter;
import com.dcp.web.security.DcpSecurityProperties;
import com.dcp.web.security.DcpTokenValidators;
import com.dcp.web.security.ProblemDetailsSecurityHandlers;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.Map;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** A minimal service using common-web exactly as real services do. */
@SpringBootApplication
public class TestApplication {

    /** Shared so tests can mint tokens this application accepts. */
    public static final TestTokens TOKENS = new TestTokens();

    @Bean
    JwtDecoder jwtDecoder(DcpSecurityProperties properties) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(TOKENS.publicKey()).build();
        decoder.setJwtValidator(DcpTokenValidators.forService(properties));
        return decoder;
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, DcpAuthorization authorization,
                                            DcpJwtAuthenticationConverter converter,
                                            ProblemDetailsSecurityHandlers handlers) throws Exception {
        return http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/api/v1/public").permitAll()
                        .requestMatchers("/internal/**").access(authorization.service("catalog.products.read"))
                        .requestMatchers("/api/v1/admin/**").access(authorization.userWithRole("ADMIN"))
                        .requestMatchers("/api/v1/**").access(authorization.user())
                        .anyRequest().denyAll())
                .oauth2ResourceServer(server -> server
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(converter))
                        .authenticationEntryPoint(handlers))
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint(handlers)
                        .accessDeniedHandler(handlers))
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .build();
    }

    @RestController
    static class Endpoints {

        @GetMapping("/api/v1/public")
        Map<String, String> open() {
            return Map.of("ok", "public");
        }

        @GetMapping("/api/v1/things")
        Map<String, String> things() {
            return Map.of("ok", "user");
        }

        @GetMapping("/api/v1/admin/things")
        Map<String, String> adminThings() {
            return Map.of("ok", "admin");
        }

        @GetMapping("/internal/v1/things")
        Map<String, String> internalThings() {
            return Map.of("ok", "service");
        }

        @PostMapping("/api/v1/things")
        Map<String, String> create(@Valid @RequestBody NewThing thing) {
            return Map.of("name", thing.name());
        }

        @GetMapping("/api/v1/conflict")
        Map<String, String> conflict() {
            throw new ApiException(HttpStatus.CONFLICT, "thing-conflict", "Conflict", "The thing already exists.");
        }

        @GetMapping("/api/v1/broken")
        Map<String, String> broken() {
            throw new IllegalStateException("SELECT secret FROM internals");
        }
    }

    record NewThing(@NotBlank @Size(max = 10) String name) {
    }
}
