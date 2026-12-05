package com.dcp.identity.unit;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.identity.client.domain.ScopeRules;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ScopeRulesTest {

    private static final Set<String> ALLOWED = Set.of("catalog.products.read", "inventory.reservations.read");

    @Test
    void scopesBelongToTheServiceNamedByTheirFirstSegment() {
        assertThat(ScopeRules.belongsTo("catalog.products.read", "catalog-service")).isTrue();
        assertThat(ScopeRules.belongsTo("catalog.products.read", "inventory-service")).isFalse();
        assertThat(ScopeRules.belongsTo("noprefix", "noprefix-service")).isFalse();
    }

    @Test
    void grantsOnlyAllowedScopesOfTheRequestedAudience() {
        assertThat(ScopeRules.grant(Set.of("catalog.products.read"), ALLOWED, "catalog-service"))
                .containsExactly("catalog.products.read");
        assertThat(ScopeRules.grant(Set.of(), ALLOWED, "inventory-service"))
                .containsExactly("inventory.reservations.read");
        assertThat(ScopeRules.grant(Set.of("inventory.reservations.read"), ALLOWED, "catalog-service")).isNull();
        assertThat(ScopeRules.grant(Set.of("catalog.products.write"), ALLOWED, "catalog-service")).isNull();
        assertThat(ScopeRules.grant(Set.of(), ALLOWED, "payment-service")).isNull();
    }
}
