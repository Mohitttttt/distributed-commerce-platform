package com.dcp.web.serviceauth;

import java.io.IOException;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

/**
 * Adds a service token to every request of a {@code RestClient} that calls one service's
 * {@code /internal/**} API. On {@code 401} the cached token is dropped and the request is retried
 * exactly once with a fresh token (PROJECT_SPEC.md §9.2). A user token is never forwarded.
 */
public final class ServiceTokenInterceptor implements ClientHttpRequestInterceptor {

    private final ServiceTokenClient tokens;
    private final String audience;
    private final String scope;

    public ServiceTokenInterceptor(ServiceTokenClient tokens, String audience, String scope) {
        this.tokens = tokens;
        this.audience = audience;
        this.scope = scope;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        request.getHeaders().setBearerAuth(tokens.token(audience, scope));
        ClientHttpResponse response = execution.execute(request, body);
        if (response.getStatusCode().value() != HttpStatus.UNAUTHORIZED.value()) {
            return response;
        }
        response.close();
        tokens.invalidate(audience, scope);
        request.getHeaders().setBearerAuth(tokens.token(audience, scope));
        return execution.execute(request, body);
    }
}
