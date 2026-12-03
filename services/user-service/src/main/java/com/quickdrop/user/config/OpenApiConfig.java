package com.quickdrop.user.config;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import org.springframework.context.annotation.Configuration;

/**
 * API docs at http://localhost:8082/swagger-ui.html.
 * The "Authorize" button takes a Keycloak access token, so you can try every endpoint from the browser.
 */
@Configuration
@OpenAPIDefinition(
        info = @Info(title = "quickdrop user-service", version = "v1",
                description = "Profiles, delivery addresses and staff workplace links"),
        security = @SecurityRequirement(name = "bearer"))
@SecurityScheme(name = "bearer", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
class OpenApiConfig {
}
