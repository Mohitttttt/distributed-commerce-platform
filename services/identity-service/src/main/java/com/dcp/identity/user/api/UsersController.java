package com.dcp.identity.user.api;

import com.dcp.identity.user.application.UserService;
import com.dcp.identity.user.domain.Role;
import com.dcp.identity.user.domain.User;
import com.dcp.web.error.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Profile and role administration (PROJECT_SPEC.md §4.2); mapping is hand-written (ADR-0004). */
@RestController
public class UsersController {

    private final UserService users;

    public UsersController(UserService users) {
        this.users = users;
    }

    @GetMapping("/api/v1/users/me")
    UserResponse me(@AuthenticationPrincipal Jwt jwt) {
        return UserResponse.from(users.get(subject(jwt)));
    }

    @GetMapping("/api/v1/admin/users/{id}/roles")
    RolesResponse roles(@PathVariable UUID id) {
        return RolesResponse.from(users.get(id));
    }

    @PatchMapping("/api/v1/admin/users/{id}/roles")
    RolesResponse replaceRoles(@PathVariable UUID id, @Valid @RequestBody RolesRequest body,
                               @AuthenticationPrincipal Jwt jwt) {
        Set<Role> roles = EnumSet.noneOf(Role.class);
        for (String value : body.roles()) {
            roles.add(Role.parse(value).orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST, "invalid-role",
                    "Invalid role", "Users may only hold the roles " + List.of(Role.values()) + ".")));
        }
        return RolesResponse.from(users.replaceRoles(subject(jwt), id, roles));
    }

    private static UUID subject(Jwt jwt) {
        try {
            return UUID.fromString(jwt.getSubject());
        } catch (IllegalArgumentException e) {
            throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden", "Not a user token.");
        }
    }

    record UserResponse(UUID id, String email, List<String> roles, Instant createdAt) {

        static UserResponse from(User user) {
            return new UserResponse(user.id(), user.email(), sortedRoles(user), user.createdAt());
        }
    }

    record RolesResponse(UUID userId, List<String> roles) {

        static RolesResponse from(User user) {
            return new RolesResponse(user.id(), sortedRoles(user));
        }
    }

    record RolesRequest(@NotEmpty @Size(max = 8) List<@jakarta.validation.constraints.NotBlank String> roles) {
    }

    private static List<String> sortedRoles(User user) {
        return user.roles().stream().map(Role::name).sorted().toList();
    }
}
