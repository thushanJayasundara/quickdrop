package com.quickdrop.catalog.config

import java.time.Duration
import java.time.ZoneId

/** Settings from environment variables (12-factor), defaults match the local docker-compose setup. */
data class Config(
    val databaseUrl: String,
    val databaseUser: String,
    val databasePassword: String,
    val kafkaBootstrap: String,
    val storeZone: ZoneId,
    val repricingInterval: Duration,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): Config {
            fun get(key: String, default: String) = env[key]?.takeIf { it.isNotBlank() } ?: default
            return Config(
                databaseUrl = get("DATABASE_URL", "jdbc:postgresql://localhost:5432/catalog_db"),
                databaseUser = get("DATABASE_USER", "quickdrop"),
                databasePassword = get("DATABASE_PASSWORD", "quickdrop"),
                kafkaBootstrap = get("KAFKA_BROKERS", "localhost:29092"),
                storeZone = ZoneId.of(get("STORE_TIMEZONE", "Europe/Helsinki")),
                repricingInterval = Duration.parse("PT" + get("REPRICING_INTERVAL", "30s").uppercase()),
            )
        }
    }
}
