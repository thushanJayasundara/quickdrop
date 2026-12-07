package com.quickdrop.order.config

import java.time.Duration

/** Settings from environment variables (12-factor), defaults match the local docker-compose setup. */
data class Config(
    val httpPort: Int,
    val jwksUrl: String,
    val expectedIssuer: String,
    val databaseUrl: String,
    val databaseUser: String,
    val databasePassword: String,
    val venueGrpcAddr: String,
    val venueDeadline: Duration,
    val kafkaBootstrap: String,
    val outboxInterval: Duration,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): Config {
            fun get(key: String, default: String) = env[key]?.takeIf { it.isNotBlank() } ?: default
            val keycloak = get("KEYCLOAK_URL", "http://localhost:8081") + "/realms/quickdrop/protocol/openid-connect"
            return Config(
                httpPort = get("HTTP_PORT", "8085").toInt(),
                jwksUrl = get("JWKS_URL", "$keycloak/certs"),
                expectedIssuer = get("EXPECTED_ISSUER", "http://localhost:8081/realms/quickdrop"),
                databaseUrl = get("DATABASE_URL", "jdbc:postgresql://localhost:5432/order_db"),
                databaseUser = get("DATABASE_USER", "quickdrop"),
                databasePassword = get("DATABASE_PASSWORD", "quickdrop"),
                venueGrpcAddr = get("VENUE_GRPC_ADDR", "localhost:9084"),
                venueDeadline = Duration.parse("PT" + get("VENUE_DEADLINE", "2s").uppercase()),
                kafkaBootstrap = get("KAFKA_BROKERS", "localhost:29092"),
                outboxInterval = Duration.parse("PT" + get("OUTBOX_INTERVAL", "1s").uppercase()),
            )
        }
    }
}
