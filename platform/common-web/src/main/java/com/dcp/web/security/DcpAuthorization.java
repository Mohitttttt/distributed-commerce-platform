package com.dcp.web.security;

import java.util.List;
import java.util.function.Predicate;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

/**
 * Endpoint rules separating the two token kinds (PROJECT_SPEC.md §9.2):
 * <ul>
 *   <li>user endpoints accept only user tokens: audience = the public API, no {@code SERVICE} role;</li>
 *   <li>{@code /internal/**} endpoints accept only service tokens: role {@code SERVICE}, the
 *       endpoint's scope, and audience = this service.</li>
 * </ul>
 * A user token is therefore rejected on internal endpoints and a service token on user endpoints.
 */
public final class DcpAuthorization {

    public static final String SERVICE_ROLE = "ROLE_SERVICE";

    private final DcpSecurityProperties properties;

    public DcpAuthorization(DcpSecurityProperties properties) {
        this.properties = properties;
    }

    /** Any authenticated user (customer or admin). */
    public AuthorizationManager<RequestAuthorizationContext> user() {
        return decide(this::isUser);
    }

    /** A user holding {@code role} (e.g. {@code "ADMIN"}). */
    public AuthorizationManager<RequestAuthorizationContext> userWithRole(String role) {
        return decide(authentication -> isUser(authentication) && hasAuthority(authentication, "ROLE_" + role));
    }

    /** A service token for this service carrying {@code scope}. */
    public AuthorizationManager<RequestAuthorizationContext> service(String scope) {
        return decide(authentication -> isServiceFor(authentication, scope));
    }

    public boolean isUser(Authentication authentication) {
        return authentication instanceof JwtAuthenticationToken jwt
                && jwt.isAuthenticated()
                && audience(jwt).contains(properties.userAudience())
                && !hasAuthority(jwt, SERVICE_ROLE);
    }

    public boolean isServiceFor(Authentication authentication, String scope) {
        return authentication instanceof JwtAuthenticationToken jwt
                && jwt.isAuthenticated()
                && properties.serviceName() != null
                && audience(jwt).contains(properties.serviceName())
                && hasAuthority(jwt, SERVICE_ROLE)
                && hasAuthority(jwt, "SCOPE_" + scope);
    }

    private static List<String> audience(JwtAuthenticationToken jwt) {
        List<String> audience = jwt.getToken().getAudience();
        return audience == null ? List.of() : audience;
    }

    private static boolean hasAuthority(Authentication authentication, String authority) {
        for (GrantedAuthority granted : authentication.getAuthorities()) {
            if (authority.equals(granted.getAuthority())) {
                return true;
            }
        }
        return false;
    }

    private static AuthorizationManager<RequestAuthorizationContext> decide(Predicate<Authentication> rule) {
        return (authentication, context) -> new AuthorizationDecision(rule.test(authentication.get()));
    }
}
