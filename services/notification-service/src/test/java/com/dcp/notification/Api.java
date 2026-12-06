package com.dcp.notification;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Minimal HTTP client for the integration tests. */
public final class Api {

    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final String base;

    Api(String base) {
        this.base = base;
    }

    public Response get(String path, String token) {
        return send("GET", path, token, null, null, null);
    }

    public Response post(String path, String token, String json) {
        return send("POST", path, token, json, "application/json", null);
    }

    /** POST with one extra header, e.g. {@code Idempotency-Key}. */
    public Response post(String path, String token, String json, String header, String value) {
        return send("POST", path, token, json, "application/json", null, header, value);
    }

    public Response put(String path, String token, String json, String ifMatch) {
        return send("PUT", path, token, json, "application/json", ifMatch);
    }

    public Response patch(String path, String token, String json, String ifMatch) {
        return send("PATCH", path, token, json, "application/merge-patch+json", ifMatch);
    }

    public Response delete(String path, String token, String ifMatch) {
        return send("DELETE", path, token, null, null, ifMatch);
    }

    private Response send(String method, String path, String token, String body, String contentType, String ifMatch,
                          String... extraHeader) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        if (ifMatch != null) {
            request.header("If-Match", ifMatch);
        }
        if (extraHeader.length == 2 && extraHeader[1] != null) {
            request.header(extraHeader[0], extraHeader[1]);
        }
        try {
            HttpResponse<String> response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body(), response);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    public record Response(int status, String body, HttpResponse<String> raw) {

        public Response assertStatus(int expected) {
            assertThat(status).as(body).isEqualTo(expected);
            return this;
        }

        public JsonNode json() {
            return JSON.readTree(body);
        }

        public String header(String name) {
            return raw.headers().firstValue(name).orElse(null);
        }
    }
}
