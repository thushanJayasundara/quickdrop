package com.quickdrop.user.adapter.in.web;

import com.quickdrop.user.application.port.in.AuthenticatedUser;
import com.quickdrop.user.domain.Role;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/** Turns a validated Keycloak JWT into the application's {@link AuthenticatedUser}. */
@Component
class CurrentUserMapper {

    AuthenticatedUser from(Jwt jwt) {
        String email = jwt.getClaimAsString("email");
        return new AuthenticatedUser(jwt.getSubject(), email, displayName(jwt, email), Role.highestOf(realmRoles(jwt)));
    }

    /** Keycloak puts realm roles in {"realm_access": {"roles": [...]}}. */
    static Collection<String> realmRoles(Jwt jwt) {
        Map<String, Object> realmAccess = jwt.getClaimAsMap("realm_access");
        if (realmAccess == null || !(realmAccess.get("roles") instanceof Collection<?> roles)) {
            return List.of();
        }
        return roles.stream().map(String::valueOf).toList();
    }

    private static String displayName(Jwt jwt, String email) {
        String name = jwt.getClaimAsString("name");
        if (name != null && !name.isBlank()) {
            return name;
        }
        String preferred = jwt.getClaimAsString("preferred_username");
        if (preferred != null && !preferred.isBlank()) {
            return preferred;
        }
        return email != null && email.contains("@") ? email.substring(0, email.indexOf('@')) : "user";
    }
}
