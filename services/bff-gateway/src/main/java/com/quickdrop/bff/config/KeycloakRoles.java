package com.quickdrop.bff.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Reads Keycloak's realm roles ({@code realm_access.roles}) from an access token.
 *
 * Keycloak puts roles in the access token only, not in the ID token. The signature is not checked
 * here on purpose: the gateway got this token itself, straight from Keycloak's token endpoint over
 * the back channel, a moment ago. (The services DO check it, every time they receive it.)
 */
public final class KeycloakRoles {
    private static final ObjectMapper JSON = new ObjectMapper();

    private KeycloakRoles() {
    }

    /** Empty when the token is not a JWT or has no realm roles. Never throws. */
    public static Set<String> fromAccessToken(String jwt) {
        Set<String> roles = new LinkedHashSet<>();
        String[] parts = jwt == null ? new String[0] : jwt.split("\\.");
        if (parts.length < 2) {
            return roles;
        }
        try {
            JsonNode claims = JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
            claims.path("realm_access").path("roles").forEach(r -> {
                if (r.isTextual()) {
                    roles.add(r.asText());
                }
            });
        } catch (Exception e) {
            // not a JWT we understand: no roles, the services will refuse what needs one
        }
        return roles;
    }
}
