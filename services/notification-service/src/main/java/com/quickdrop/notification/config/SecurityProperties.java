package com.quickdrop.notification.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.util.List;

/**
 * Where to fetch Keycloak's public keys, which issuer to accept, and which web pages may open
 * a WebSocket. In Docker keys come from http://keycloak:8080, tokens say http://localhost:8081.
 */
@Validated
@ConfigurationProperties(prefix = "quickdrop.security")
public record SecurityProperties(@NotBlank String jwkSetUri, @NotBlank String expectedIssuer,
                                 @NotEmpty List<String> allowedOrigins) {
}
