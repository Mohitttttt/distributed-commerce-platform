package com.dcp.identity.client.api;

import com.dcp.identity.auth.application.ClientIpResolver;
import com.dcp.identity.client.application.ClientCredentialsService;
import com.dcp.identity.client.domain.ServiceClient;
import com.dcp.identity.throttle.LoginThrottle;
import com.dcp.identity.throttle.ThrottleDecision;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /oauth2/token}: the client-credentials grant only (RFC 6749 §4.4), with client
 * authentication by HTTP Basic ({@code client_secret_basic}) and the target service named by
 * {@code audience}. Errors use the RFC 6749 §5.2 format, not problem details, because OAuth2
 * clients expect it. Never routed by the gateway (PROJECT_SPEC.md §4.1, §4.2).
 */
@RestController
public class TokenEndpoint {

    private final ClientCredentialsService service;
    private final LoginThrottle throttle;
    private final ClientIpResolver clientIps;

    public TokenEndpoint(ClientCredentialsService service, LoginThrottle throttle, ClientIpResolver clientIps) {
        this.service = service;
        this.throttle = throttle;
        this.clientIps = clientIps;
    }

    @PostMapping(path = "/oauth2/token", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Map<String, Object>> token(
            @RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody MultiValueMap<String, String> form, HttpServletRequest request) {
        ThrottleDecision decision = throttle.check("token", clientIps.resolve(request));
        if (!decision.allowed()) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfter().toSeconds()))
                    .cacheControl(CacheControl.noStore())
                    .body(error("slow_down", "Too many token requests"));
        }
        Optional<String[]> credentials = basicCredentials(authorization);
        if (credentials.isEmpty()) {
            return invalidClient();
        }
        Optional<ServiceClient> client = service.authenticate(credentials.get()[0], credentials.get()[1]);
        if (client.isEmpty()) {
            return invalidClient();
        }
        String grantType = single(form, "grant_type");
        if (grantType == null) {
            return badRequest("invalid_request", "grant_type is required exactly once");
        }
        if (!"client_credentials".equals(grantType)) {
            return badRequest("unsupported_grant_type", "Only client_credentials is supported");
        }
        if (form.containsKey("audience") && single(form, "audience") == null
                || form.containsKey("scope") && single(form, "scope") == null) {
            return badRequest("invalid_request", "Parameters must not be repeated");
        }
        Set<String> scopes = ServiceClient.split(single(form, "scope"));
        ClientCredentialsService.Grant grant = service.grant(client.get(), single(form, "audience"), scopes);
        if (grant.isError()) {
            return badRequest(grant.error(), grant.errorDescription());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", grant.accessToken());
        body.put("token_type", "Bearer");
        body.put("expires_in", grant.expiresIn());
        body.put("scope", grant.scope());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header("Pragma", "no-cache").body(body);
    }

    /** RFC 6749 §2.3.1: client id and secret are form-urlencoded before Basic encoding. */
    static Optional<String[]> basicCredentials(String authorization) {
        if (authorization == null || !authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            return Optional.empty();
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(authorization.substring(6).trim()),
                    StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            if (colon <= 0) {
                return Optional.empty();
            }
            String id = URLDecoder.decode(decoded.substring(0, colon), StandardCharsets.UTF_8);
            String secret = URLDecoder.decode(decoded.substring(colon + 1), StandardCharsets.UTF_8);
            return id.isEmpty() || secret.isEmpty() ? Optional.empty() : Optional.of(new String[] {id, secret});
        } catch (IllegalArgumentException malformed) {
            return Optional.empty();
        }
    }

    private static String single(MultiValueMap<String, String> form, String name) {
        var values = form.get(name);
        return values == null || values.size() != 1 ? null : values.get(0);
    }

    private static ResponseEntity<Map<String, Object>> invalidClient() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"dcp\"")
                .cacheControl(CacheControl.noStore())
                .body(error("invalid_client", "Client authentication failed"));
    }

    private static ResponseEntity<Map<String, Object>> badRequest(String code, String description) {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(error(code, description));
    }

    private static Map<String, Object> error(String code, String description) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", code);
        body.put("error_description", description);
        return body;
    }
}
