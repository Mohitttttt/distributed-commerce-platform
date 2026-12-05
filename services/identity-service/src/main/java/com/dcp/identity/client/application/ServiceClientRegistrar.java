package com.dcp.identity.client.application;

import com.dcp.identity.client.domain.ScopeRules;
import com.dcp.identity.client.domain.ServiceClient;
import com.dcp.identity.client.persistence.ServiceClientRepository;
import com.dcp.identity.config.IdentityProperties;
import java.util.HashSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Registers the configured service clients at startup (PROJECT_SPEC.md §9.2): secrets come from
 * environment variables and are stored only as BCrypt hashes; a changed secret is re-hashed.
 * Every configured scope must belong to one of the client's audiences.
 */
@Component
public class ServiceClientRegistrar {

    private static final Logger log = LoggerFactory.getLogger(ServiceClientRegistrar.class);

    private final ServiceClientRepository clients;
    private final PasswordEncoder passwordEncoder;
    private final IdentityProperties properties;

    public ServiceClientRegistrar(ServiceClientRepository clients, PasswordEncoder passwordEncoder,
                                  IdentityProperties properties) {
        this.clients = clients;
        this.passwordEncoder = passwordEncoder;
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void register() {
        Set<String> seen = new HashSet<>();
        for (IdentityProperties.ServiceClient configured : properties.serviceClients()) {
            if (!seen.add(configured.clientId())) {
                throw new IllegalStateException("Duplicate service client " + configured.clientId());
            }
            validate(configured);
            ServiceClient existing = clients.findById(configured.clientId()).orElse(null);
            if (existing == null) {
                clients.save(new ServiceClient(configured.clientId(), passwordEncoder.encode(configured.secret()),
                        configured.scopes(), configured.audiences()));
                log.info("Registered service client {}", configured.clientId());
                continue;
            }
            String newHash = passwordEncoder.matches(configured.secret(), existing.secretHash())
                    ? null
                    : passwordEncoder.encode(configured.secret());
            if (existing.reconfigure(newHash, configured.scopes(), configured.audiences())) {
                log.info("Updated service client {}", configured.clientId());
            }
        }
    }

    private static void validate(IdentityProperties.ServiceClient client) {
        if (client.secret().length() < 24) {
            throw new IllegalStateException("Secret for service client " + client.clientId()
                    + " must be at least 24 characters");
        }
        Set<String> audiences = ServiceClient.split(client.audiences());
        for (String scope : ServiceClient.split(client.scopes())) {
            if (audiences.stream().noneMatch(audience -> ScopeRules.belongsTo(scope, audience))) {
                throw new IllegalStateException("Scope " + scope + " of service client " + client.clientId()
                        + " belongs to none of its audiences " + audiences);
            }
        }
    }
}
