package com.quickdrop.replenishment.config

import java.time.Duration

/** Settings from environment variables (12-factor), defaults match the local docker-compose setup. */
data class Config(
    val httpPort: Int,
    val databaseUrl: String,
    val databaseUser: String,
    val databasePassword: String,
    val kafkaBootstrap: String,
    val inventoryAddress: String,
    val inventoryDeadline: Duration,
    val authEnabled: Boolean,
    val jwksUrl: String,
    val expectedIssuer: String,
    val tokenUrl: String,
    val clientId: String,
    val clientSecret: String,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): Config {
            fun get(key: String, default: String) = env[key]?.takeIf { it.isNotBlank() } ?: default
            val keycloak = get("KEYCLOAK_URL", "http://localhost:8081") + "/realms/quickdrop/protocol/openid-connect"
            return Config(
                httpPort = get("HTTP_PORT", "8087").toInt(),
                databaseUrl = get("DATABASE_URL", "jdbc:postgresql://localhost:5432/replenishment_db"),
                databaseUser = get("DATABASE_USER", "quickdrop"),
                databasePassword = get("DATABASE_PASSWORD", "quickdrop"),
                kafkaBootstrap = get("KAFKA_BROKERS", "localhost:29092"),
                inventoryAddress = get("INVENTORY_GRPC_ADDR", "localhost:9088"),
                inventoryDeadline = Duration.parse("PT" + get("INVENTORY_DEADLINE", "2s").uppercase()),
                authEnabled = get("AUTH_ENABLED", "true") != "false",
                jwksUrl = get("JWKS_URL", "$keycloak/certs"),
                expectedIssuer = get("EXPECTED_ISSUER", "http://localhost:8081/realms/quickdrop"),
                tokenUrl = get("TOKEN_URL", "$keycloak/token"),
                clientId = get("CLIENT_ID", "replenishment-service"),
                // Local development secret from infra/keycloak; in production this comes from a secret store.
                clientSecret = get("CLIENT_SECRET", "replenishment-dev-secret"),
            )
        }
    }
}
