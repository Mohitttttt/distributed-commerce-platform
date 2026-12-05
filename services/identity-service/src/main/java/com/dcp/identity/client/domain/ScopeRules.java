package com.dcp.identity.client.domain;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Which scopes a service token may carry (PROJECT_SPEC.md §9.2). A scope names its owning service
 * in its first segment ({@code catalog.products.read} belongs to {@code catalog-service}), so a
 * token minted for one audience can never carry another service's scopes.
 */
public final class ScopeRules {

    private ScopeRules() {
    }

    public static boolean belongsTo(String scope, String audience) {
        int dot = scope.indexOf('.');
        return dot > 0 && audience.equals(scope.substring(0, dot) + "-service");
    }

    /**
     * Scopes to grant, or {@code null} when the request is not allowed. With no requested scope the
     * client receives every scope it holds for that audience.
     */
    public static Set<String> grant(Set<String> requested, Set<String> allowed, String audience) {
        Set<String> granted = new LinkedHashSet<>();
        if (requested.isEmpty()) {
            allowed.stream().filter(scope -> belongsTo(scope, audience)).forEach(granted::add);
            return granted.isEmpty() ? null : granted;
        }
        for (String scope : requested) {
            if (!allowed.contains(scope) || !belongsTo(scope, audience)) {
                return null;
            }
            granted.add(scope);
        }
        return granted;
    }
}
