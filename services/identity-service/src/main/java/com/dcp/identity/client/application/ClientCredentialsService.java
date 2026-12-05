package com.dcp.identity.client.application;

import com.dcp.identity.client.domain.ScopeRules;
import com.dcp.identity.client.domain.ServiceClient;
import com.dcp.identity.client.persistence.ServiceClientRepository;
import com.dcp.identity.token.application.TokenIssuer;
import java.util.Optional;
import java.util.Set;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** OAuth2 client-credentials grant for service identities (PROJECT_SPEC.md §9.2, ADR-0004). */
@Service
public class ClientCredentialsService {

    private final ServiceClientRepository clients;
    private final PasswordEncoder passwordEncoder;
    private final TokenIssuer tokenIssuer;
    /** Compared against for unknown client ids, so timing does not reveal registered clients. */
    private final String dummyHash;

    public ClientCredentialsService(ServiceClientRepository clients, PasswordEncoder passwordEncoder,
                                    TokenIssuer tokenIssuer) {
        this.clients = clients;
        this.passwordEncoder = passwordEncoder;
        this.tokenIssuer = tokenIssuer;
        this.dummyHash = passwordEncoder.encode("not-a-real-client-secret-value");
    }

    @Transactional(readOnly = true)
    public Optional<ServiceClient> authenticate(String clientId, String secret) {
        Optional<ServiceClient> client = clients.findById(clientId).filter(ServiceClient::enabled);
        if (client.isEmpty()) {
            passwordEncoder.matches(secret, dummyHash);
            return Optional.empty();
        }
        return passwordEncoder.matches(secret, client.get().secretHash()) ? client : Optional.empty();
    }

    public Grant grant(ServiceClient client, String audience, Set<String> requestedScopes) {
        if (audience == null || audience.isBlank()) {
            return Grant.error("invalid_request", "The audience parameter is required");
        }
        if (!client.allowedAudiences().contains(audience)) {
            return Grant.error("invalid_target", "The client may not request tokens for this audience");
        }
        Set<String> granted = ScopeRules.grant(requestedScopes, client.allowedScopes(), audience);
        if (granted == null) {
            return Grant.error("invalid_scope", "The requested scope is not allowed for this audience");
        }
        String scope = String.join(" ", granted);
        TokenIssuer.IssuedToken token = tokenIssuer.serviceAccessToken(client.clientId(), audience, scope);
        return new Grant(token.value(), token.expiresInSeconds(), scope, null, null);
    }

    public record Grant(String accessToken, long expiresIn, String scope, String error, String errorDescription) {

        static Grant error(String error, String description) {
            return new Grant(null, 0, null, error, description);
        }

        public boolean isError() {
            return error != null;
        }
    }
}
