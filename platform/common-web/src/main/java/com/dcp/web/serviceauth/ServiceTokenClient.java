package com.dcp.web.serviceauth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

/**
 * Obtains service tokens from Identity with the OAuth2 client-credentials grant
 * (PROJECT_SPEC.md §9.2), caches one token per (audience, scope), and refreshes it proactively
 * {@link #REFRESH_MARGIN} before it expires. The client secret is sent only in the HTTP Basic
 * header of the token request and is never logged.
 */
public final class ServiceTokenClient {

    static final Duration REFRESH_MARGIN = Duration.ofSeconds(60);

    private final RestClient tokenEndpoint;
    private final String clientId;
    private final String clientSecret;
    private final Clock clock;
    private final Map<Key, CachedToken> cache = new ConcurrentHashMap<>();

    public ServiceTokenClient(RestClient.Builder builder, String tokenUri, String clientId, String clientSecret,
                              Clock clock) {
        this.tokenEndpoint = builder.baseUrl(Objects.requireNonNull(tokenUri, "tokenUri")).build();
        this.clientId = Objects.requireNonNull(clientId, "clientId");
        this.clientSecret = Objects.requireNonNull(clientSecret, "clientSecret");
        this.clock = clock;
    }

    /** A valid token for calling {@code audience} with {@code scope}, from cache when still fresh. */
    public String token(String audience, String scope) {
        Key key = new Key(audience, scope);
        return cache.compute(key, (k, cached) -> cached != null && cached.freshAt(clock.instant())
                ? cached
                : fetch(k)).value();
    }

    /** Drops a cached token, e.g. after the target service rejected it with 401. */
    public void invalidate(String audience, String scope) {
        cache.remove(new Key(audience, scope));
    }

    private CachedToken fetch(Key key) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        form.add("audience", key.audience());
        form.add("scope", key.scope());
        Instant requestedAt = clock.instant();
        TokenResponse response = tokenEndpoint.post()
                .headers(headers -> headers.setBasicAuth(clientId, clientSecret))
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .accept(MediaType.APPLICATION_JSON)
                .body(form)
                .retrieve()
                .body(TokenResponse.class);
        if (response == null || response.access_token() == null || response.expires_in() <= 0) {
            throw new IllegalStateException("Identity returned no usable service token");
        }
        return new CachedToken(response.access_token(), requestedAt.plusSeconds(response.expires_in()));
    }

    private record Key(String audience, String scope) {
    }

    private record CachedToken(String value, Instant expiresAt) {

        boolean freshAt(Instant now) {
            return now.isBefore(expiresAt.minus(REFRESH_MARGIN));
        }
    }

    /** RFC 6749 §5.1 response; field names follow the wire format. */
    record TokenResponse(String access_token, String token_type, long expires_in, String scope) {
    }
}
