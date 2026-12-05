package com.dcp.gateway.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebExceptionHandler;
import reactor.core.publisher.Mono;

/**
 * Renders every error the gateway itself produces (no route, oversized body, downstream
 * unreachable, unexpected failures) as a problem document. Internal details are logged, never
 * returned. Runs before Boot's default error handler.
 */
@Component
@Order(-2)
public class ProblemErrorWebExceptionHandler implements WebExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ProblemErrorWebExceptionHandler.class);

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        HttpStatusCode code = statusOf(ex);
        HttpStatus status = HttpStatus.resolve(code.value());
        if (status == null) {
            status = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        if (status.is5xxServerError()) {
            log.warn("Gateway error {} for {}: {}", status.value(), exchange.getRequest().getPath(), ex.toString());
        }
        String type = status.name().toLowerCase().replace('_', '-');
        String detail = switch (status.value()) {
            case 404 -> "No route matches this request.";
            case 413 -> "The request body is too large.";
            case 502, 503, 504 -> "The service is temporarily unavailable.";
            default -> status.getReasonPhrase() + ".";
        };
        return ProblemResponses.write(exchange, status, type, status.getReasonPhrase(), detail);
    }

    /** Downstream connection failures are 503 and connect timeouts 504, never a generic 500. */
    static HttpStatusCode statusOf(Throwable ex) {
        if (ex instanceof ResponseStatusException status) {
            return status.getStatusCode();
        }
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.ConnectException || cause instanceof java.nio.channels.UnresolvedAddressException
                    || cause instanceof java.net.UnknownHostException) {
                return HttpStatus.SERVICE_UNAVAILABLE;
            }
            if (cause instanceof java.util.concurrent.TimeoutException
                    || cause instanceof io.netty.channel.ConnectTimeoutException) {
                return HttpStatus.GATEWAY_TIMEOUT;
            }
        }
        return HttpStatus.INTERNAL_SERVER_ERROR;
    }
}
