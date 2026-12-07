package com.quickdrop.bff.config;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

class KeycloakRolesTest {

    private static String jwt(String payloadJson) {
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        return b64.encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + b64.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8)) + ".signature";
    }

    @Test
    void readsRealmRolesFromAKeycloakAccessToken() {
        String token = jwt("""
                {"sub":"u-1","realm_access":{"roles":["ADMIN","default-roles-quickdrop"]}}""");
        assertThat(KeycloakRoles.fromAccessToken(token)).containsExactly("ADMIN", "default-roles-quickdrop");
    }

    @Test
    void noRolesWhenTheTokenHasNoneOrIsNotAJwt() {
        assertThat(KeycloakRoles.fromAccessToken(jwt("{\"sub\":\"u-1\"}"))).isEmpty();
        assertThat(KeycloakRoles.fromAccessToken("opaque-token")).isEmpty();
        assertThat(KeycloakRoles.fromAccessToken("a.!!!not-base64!!!.c")).isEmpty();
        assertThat(KeycloakRoles.fromAccessToken(null)).isEmpty();
    }
}
