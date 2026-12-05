package com.dcp.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.dcp.test.TestTokens;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** Role administration and RBAC (PROJECT_SPEC.md §4.2, §9.1). */
class AdminRolesIT extends IdentityIntegrationTest {

    @Test
    void adminsCanReadAndReplaceRoles() {
        String adminToken = adminToken();
        String email = uniqueEmail();
        String customerToken = registerAndLogin(email).text("accessToken");
        UUID userId = userId(email);

        JsonNode roles = http.get("/api/v1/admin/users/" + userId + "/roles", adminToken).assertStatus(200).json();
        assertThat(roles.get("roles").get(0).asString()).isEqualTo("CUSTOMER");

        JsonNode updated = http.patch("/api/v1/admin/users/" + userId + "/roles", adminToken,
                Http.json("roles", List.of("CUSTOMER", "ADMIN"))).assertStatus(200).json();
        assertThat(updated.get("roles").toString()).isEqualTo("[\"ADMIN\",\"CUSTOMER\"]");

        // The old token still carries only CUSTOMER; a fresh login picks up ADMIN.
        http.get("/api/v1/admin/users/" + userId + "/roles", customerToken).assertStatus(403);
        String promoted = http.post("/api/v1/auth/login", Http.json("email", email, "password", GOOD_PASSWORD))
                .assertStatus(200).text("accessToken");
        http.get("/api/v1/admin/users/" + userId + "/roles", promoted).assertStatus(200);
    }

    @Test
    void serviceRoleCanNeverBeAssignedToAUser() {
        String adminToken = adminToken();
        String email = uniqueEmail();
        registerAndLogin(email);

        Http.Response response = http.patch("/api/v1/admin/users/" + userId(email) + "/roles", adminToken,
                Http.json("roles", List.of("SERVICE"))).assertStatus(400);
        assertThat(response.text("type")).isEqualTo("urn:problem-type:dcp:invalid-role");
        assertThat(jdbc.queryForList("SELECT role FROM user_roles WHERE user_id = ?", String.class, userId(email)))
                .containsExactly("CUSTOMER");
    }

    @Test
    void theDatabaseAlsoRefusesTheServiceRoleForUsers() {
        String email = uniqueEmail();
        registerAndLogin(email);
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'SERVICE')", userId(email)))
                .hasMessageContaining("user_roles_no_service");
    }

    @Test
    void adminsCannotDemoteThemselves() {
        String adminToken = adminToken();
        http.patch("/api/v1/admin/users/" + userId(ADMIN_EMAIL) + "/roles", adminToken,
                Http.json("roles", List.of("CUSTOMER"))).assertStatus(409);
    }

    @Test
    void customersAndAnonymousCallersCannotUseAdminEndpoints() {
        String email = uniqueEmail();
        String customerToken = registerAndLogin(email).text("accessToken");
        String path = "/api/v1/admin/users/" + userId(email) + "/roles";

        http.get(path, customerToken).assertStatus(403);
        http.patch(path, customerToken, Http.json("roles", List.of("ADMIN"))).assertStatus(403);
        http.get(path).assertStatus(401);
    }

    @Test
    void unknownUsersAreNotFound() {
        http.get("/api/v1/admin/users/" + UUID.randomUUID() + "/roles", adminToken()).assertStatus(404);
    }

    @Test
    void tokensFromAnotherIssuerKeyAreRejected() {
        String forged = new TestTokens().admin(userId(ADMIN_EMAIL).toString());
        http.get("/api/v1/admin/users/" + userId(ADMIN_EMAIL) + "/roles", forged).assertStatus(401);
    }

    @Test
    void unlistedPathsAreDenied() {
        String adminToken = adminToken();
        assertThat(http.get("/internal/v1/anything", adminToken).status()).isIn(403, 404);
        http.get("/api/v1/auth/login").assertStatus(401);
    }

    private String adminToken() {
        return http.post("/api/v1/auth/login", Http.json("email", ADMIN_EMAIL, "password", ADMIN_PASSWORD))
                .assertStatus(200).text("accessToken");
    }

    private UUID userId(String email) {
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", UUID.class, email);
    }
}
