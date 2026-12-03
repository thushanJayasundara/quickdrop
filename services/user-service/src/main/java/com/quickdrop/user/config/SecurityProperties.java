package com.quickdrop.user.config;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Where to fetch Keycloak's public keys, and which issuer to accept.
 * In Docker these differ: keys come from http://keycloak:8080, tokens say http://localhost:8081.
 */
@Validated
@ConfigurationProperties(prefix = "quickdrop.security")
public record SecurityProperties(@NotBlank String jwkSetUri, @NotBlank String expectedIssuer) {
}
