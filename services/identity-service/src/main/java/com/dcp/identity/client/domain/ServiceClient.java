package com.dcp.identity.client.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

/** A registered service identity (PROJECT_SPEC.md §9.2). The secret is stored only as a hash. */
@Entity
@Table(name = "service_clients")
public class ServiceClient {

    @Id
    @Column(name = "client_id", length = 64)
    private String clientId;

    @Column(name = "secret_hash", nullable = false, length = 100)
    private String secretHash;

    @Column(name = "allowed_scopes", nullable = false, length = 1000)
    private String allowedScopes;

    @Column(name = "allowed_audiences", nullable = false, length = 1000)
    private String allowedAudiences;

    @Column(nullable = false)
    private boolean enabled;

    @Version
    private Long version;

    protected ServiceClient() {
    }

    public ServiceClient(String clientId, String secretHash, String allowedScopes, String allowedAudiences) {
        this.clientId = clientId;
        this.secretHash = secretHash;
        this.allowedScopes = normalise(allowedScopes);
        this.allowedAudiences = normalise(allowedAudiences);
        this.enabled = true;
    }

    /** Applies configuration; returns whether anything changed. */
    public boolean reconfigure(String newSecretHash, String scopes, String audiences) {
        boolean changed = false;
        if (newSecretHash != null) {
            secretHash = newSecretHash;
            changed = true;
        }
        String normalisedScopes = normalise(scopes);
        String normalisedAudiences = normalise(audiences);
        if (!normalisedScopes.equals(allowedScopes) || !normalisedAudiences.equals(allowedAudiences) || !enabled) {
            allowedScopes = normalisedScopes;
            allowedAudiences = normalisedAudiences;
            enabled = true;
            changed = true;
        }
        return changed;
    }

    public String clientId() {
        return clientId;
    }

    public String secretHash() {
        return secretHash;
    }

    public boolean enabled() {
        return enabled;
    }

    public Set<String> allowedScopes() {
        return split(allowedScopes);
    }

    public Set<String> allowedAudiences() {
        return split(allowedAudiences);
    }

    public static Set<String> split(String values) {
        Set<String> result = new LinkedHashSet<>();
        if (values != null) {
            Arrays.stream(values.trim().split("\\s+")).filter(v -> !v.isEmpty()).forEach(result::add);
        }
        return result;
    }

    private static String normalise(String values) {
        return String.join(" ", split(values));
    }
}
