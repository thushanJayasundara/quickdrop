package com.quickdrop.venue.config

/** Settings from environment variables (12-factor), defaults match the local docker-compose setup. */
data class Config(
    val httpPort: Int,
    val grpcPort: Int,
    val jwksUrl: String,
    val expectedIssuer: String,
    val databaseUrl: String,
    val databaseUser: String,
    val databasePassword: String,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): Config {
            fun get(key: String, default: String) = env[key]?.takeIf { it.isNotBlank() } ?: default
            val keycloak = get("KEYCLOAK_URL", "http://localhost:8081") + "/realms/quickdrop/protocol/openid-connect"
            return Config(
                httpPort = get("HTTP_PORT", "8084").toInt(),
                grpcPort = get("GRPC_PORT", "9084").toInt(),
                jwksUrl = get("JWKS_URL", "$keycloak/certs"),
                // The issuer in tokens is the URL the browser used, also when we fetch keys over the Docker network.
                expectedIssuer = get("EXPECTED_ISSUER", "http://localhost:8081/realms/quickdrop"),
                databaseUrl = get("DATABASE_URL", "jdbc:postgresql://localhost:5432/venue_db"),
                databaseUser = get("DATABASE_USER", "quickdrop"),
                databasePassword = get("DATABASE_PASSWORD", "quickdrop"),
            )
        }
    }
}
