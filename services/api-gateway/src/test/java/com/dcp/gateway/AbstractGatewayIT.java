package com.dcp.gateway;

import com.dcp.test.TestTokens;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Runs the real gateway on a random port. Every route and the JWKS point at {@link DownstreamStub};
 * the payment route points at a closed port to model an unavailable service. Redis is configured by
 * subclasses.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
abstract class AbstractGatewayIT {

    static final TestTokens TOKENS = new TestTokens();
    static final DownstreamStub STUB = new DownstreamStub(TOKENS);
    static final String ALLOWED_ORIGIN = "https://shop.dcp.test";
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void routes(DynamicPropertyRegistry registry) {
        for (String service : new String[] {"IDENTITY", "CATALOG", "INVENTORY", "ORDER", "NOTIFICATION"}) {
            registry.add(service + "_SERVICE_URL", STUB::baseUrl);
        }
        registry.add("PAYMENT_SERVICE_URL", () -> "http://127.0.0.1:" + closedPort());
        registry.add("dcp.gateway.issuer", () -> TestTokens.ISSUER);
        registry.add("dcp.gateway.jwk-set-uri", () -> STUB.baseUrl() + "/.well-known/jwks.json");
        registry.add("dcp.gateway.cors-allowed-origins", () -> ALLOWED_ORIGIN);
        // Auth routes: 3 requests, then effectively no refill during a test.
        registry.add("dcp.gateway.rate-limit.auth.capacity", () -> "3");
        registry.add("dcp.gateway.rate-limit.auth.refill-per-second", () -> "0.01");
        registry.add("dcp.gateway.rate-limit.fallback-auth.capacity", () -> "2");
        registry.add("dcp.gateway.rate-limit.fallback-auth.refill-per-second", () -> "0.005");
    }

    @BeforeEach
    void resetStub() {
        STUB.clear();
    }

    Response get(String path, String token, String... headers) {
        HttpRequest.Builder builder = request(path, headers).GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return send(builder);
    }

    Response post(String path, String token, String body, String... headers) {
        HttpRequest.Builder builder = request(path, headers).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        return send(builder);
    }

    Response options(String path, String... headers) {
        return send(request(path, headers).method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
    }

    private HttpRequest.Builder request(String path, String... headers) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30));
        for (int i = 0; i < headers.length; i += 2) {
            builder.header(headers[i], headers[i + 1]);
        }
        return builder;
    }

    private static Response send(HttpRequest.Builder builder) {
        try {
            return new Response(CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    record Response(HttpResponse<String> raw) {

        int status() {
            return raw.statusCode();
        }

        String body() {
            return raw.body();
        }

        String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }
    }
}
