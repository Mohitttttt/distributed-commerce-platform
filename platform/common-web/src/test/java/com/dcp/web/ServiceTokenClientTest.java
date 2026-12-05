package com.dcp.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.dcp.web.serviceauth.ServiceTokenClient;
import com.dcp.web.serviceauth.ServiceTokenInterceptor;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/** Client side of PROJECT_SPEC.md §9.2: obtain, cache, refresh proactively, retry once on 401. */
class ServiceTokenClientTest {

    private static final String TOKEN_URI = "http://identity/oauth2/token";
    private static final String BASIC = "Basic " + Base64.getEncoder()
            .encodeToString("order-service:s3cret".getBytes(StandardCharsets.UTF_8));

    private MutableClock clock;
    private MockRestServiceServer identity;
    private ServiceTokenClient tokens;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(Instant.parse("2026-12-06T10:00:00Z"));
        RestClient.Builder builder = RestClient.builder();
        identity = MockRestServiceServer.bindTo(builder).build();
        tokens = new ServiceTokenClient(builder, TOKEN_URI, "order-service", "s3cret", clock);
    }

    @Test
    void requestsAClientCredentialsTokenWithBasicAuthAndCachesIt() {
        identity.expect(ExpectedCount.once(), requestTo(TOKEN_URI))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Authorization", BASIC))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(content().formDataContains(java.util.Map.of(
                        "grant_type", "client_credentials",
                        "audience", "catalog-service",
                        "scope", "catalog.products.read")))
                .andRespond(tokenResponse("token-1", 300));

        assertThat(tokens.token("catalog-service", "catalog.products.read")).isEqualTo("token-1");
        clock.advance(Duration.ofSeconds(200));
        assertThat(tokens.token("catalog-service", "catalog.products.read")).isEqualTo("token-1");
        identity.verify();
    }

    @Test
    void refreshesProactivelyOneMinuteBeforeExpiry() {
        identity.expect(requestTo(TOKEN_URI)).andRespond(tokenResponse("token-1", 300));
        identity.expect(requestTo(TOKEN_URI)).andRespond(tokenResponse("token-2", 300));

        assertThat(tokens.token("catalog-service", "catalog.products.read")).isEqualTo("token-1");
        clock.advance(Duration.ofSeconds(240));
        assertThat(tokens.token("catalog-service", "catalog.products.read")).isEqualTo("token-2");
        identity.verify();
    }

    @Test
    void cachesSeparatelyPerAudienceAndScope() {
        identity.expect(requestTo(TOKEN_URI)).andRespond(tokenResponse("catalog-token", 300));
        identity.expect(requestTo(TOKEN_URI)).andRespond(tokenResponse("inventory-token", 300));

        assertThat(tokens.token("catalog-service", "catalog.products.read")).isEqualTo("catalog-token");
        assertThat(tokens.token("inventory-service", "inventory.reservations.read")).isEqualTo("inventory-token");
        identity.verify();
    }

    @Test
    void interceptorRetriesExactlyOnceWithAFreshTokenAfter401() {
        identity.expect(requestTo(TOKEN_URI)).andRespond(tokenResponse("stale", 300));
        identity.expect(requestTo(TOKEN_URI)).andRespond(tokenResponse("fresh", 300));

        RestClient.Builder catalogBuilder = RestClient.builder()
                .requestInterceptor(new ServiceTokenInterceptor(tokens, "catalog-service", "catalog.products.read"));
        MockRestServiceServer catalog = MockRestServiceServer.bindTo(catalogBuilder).build();
        catalog.expect(requestTo("http://catalog/internal/v1/products"))
                .andExpect(header("Authorization", "Bearer stale"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));
        catalog.expect(requestTo("http://catalog/internal/v1/products"))
                .andExpect(header("Authorization", "Bearer fresh"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        String body = catalogBuilder.build().get().uri("http://catalog/internal/v1/products")
                .retrieve().body(String.class);

        assertThat(body).isEqualTo("[]");
        identity.verify();
        catalog.verify();
    }

    @Test
    void aSecond401IsReturnedToTheCallerNotRetriedAgain() {
        identity.expect(ExpectedCount.times(2), requestTo(TOKEN_URI)).andRespond(tokenResponse("rejected", 300));

        RestClient.Builder catalogBuilder = RestClient.builder()
                .requestInterceptor(new ServiceTokenInterceptor(tokens, "catalog-service", "catalog.products.read"));
        MockRestServiceServer catalog = MockRestServiceServer.bindTo(catalogBuilder).build();
        catalog.expect(ExpectedCount.times(2), requestTo("http://catalog/internal/v1/products"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        int status = catalogBuilder.build().get().uri("http://catalog/internal/v1/products")
                .exchange((request, response) -> response.getStatusCode().value());

        assertThat(status).isEqualTo(401);
        catalog.verify();
    }

    private static org.springframework.test.web.client.ResponseCreator tokenResponse(String token, int seconds) {
        return withSuccess("{\"access_token\":\"" + token + "\",\"token_type\":\"Bearer\",\"expires_in\":" + seconds
                + ",\"scope\":\"catalog.products.read\"}", MediaType.APPLICATION_JSON);
    }

    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
