package com.dcp.gateway.web;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * First filter at the edge (PROJECT_SPEC.md §4.1, §10): assigns the correlation ID, removes
 * headers that only trusted infrastructure may set (so clients cannot spoof identity or address),
 * and sets {@code X-Real-IP} to the connecting client's address for downstream throttling.
 * Runs before Spring Security so even rejected requests carry a correlation ID.
 */
public final class EdgeHeadersWebFilter implements WebFilter, Ordered {

    public static final String CORRELATION_HEADER = "X-Correlation-Id";
    public static final String REAL_IP_HEADER = "X-Real-IP";
    public static final String CORRELATION_ATTRIBUTE = EdgeHeadersWebFilter.class.getName() + ".correlationId";
    public static final String CLIENT_IP_ATTRIBUTE = EdgeHeadersWebFilter.class.getName() + ".clientIp";

    /** Headers clients may never supply; matched case-insensitively. */
    static final List<String> UNTRUSTED_HEADERS = List.of(
            "x-user-id", "x-user-roles", "x-user-email", "x-real-ip", "x-internal-token",
            "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto", "x-forwarded-port", "forwarded");

    private static final Pattern VALID_CORRELATION_ID = Pattern.compile("[A-Za-z0-9._-]{8,64}");

    @Override
    public int getOrder() {
        // Before Spring Security's WebFilterChainProxy (-100) and the gateway handler.
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String incoming = request.getHeaders().getFirst(CORRELATION_HEADER);
        String correlationId = incoming != null && VALID_CORRELATION_ID.matcher(incoming).matches()
                ? incoming
                : UUID.randomUUID().toString();
        String clientIp = clientIp(request);

        ServerHttpRequest sanitised = request.mutate().headers(headers -> {
            List<String> untrusted = headers.headerNames().stream()
                    .filter(name -> UNTRUSTED_HEADERS.contains(name.toLowerCase(Locale.ROOT)))
                    .toList();
            untrusted.forEach(headers::remove);
            headers.set(CORRELATION_HEADER, correlationId);
            headers.set(REAL_IP_HEADER, clientIp);
        }).build();

        exchange.getAttributes().put(CORRELATION_ATTRIBUTE, correlationId);
        exchange.getAttributes().put(CLIENT_IP_ATTRIBUTE, clientIp);
        exchange.getResponse().getHeaders().set(CORRELATION_HEADER, correlationId);
        return chain.filter(exchange.mutate().request(sanitised).build());
    }

    private static String clientIp(ServerHttpRequest request) {
        InetSocketAddress remote = request.getRemoteAddress();
        if (remote == null) {
            return "unknown";
        }
        return remote.getAddress() != null ? remote.getAddress().getHostAddress() : remote.getHostString();
    }
}
