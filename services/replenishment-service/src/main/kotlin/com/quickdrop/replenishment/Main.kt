package com.quickdrop.replenishment

import com.auth0.jwk.JwkProviderBuilder
import com.quickdrop.replenishment.adapter.`in`.kafka.ConsumerSettings
import com.quickdrop.replenishment.adapter.`in`.kafka.KafkaStockConsumer
import com.quickdrop.replenishment.adapter.`in`.kafka.StockEventHandler
import com.quickdrop.replenishment.adapter.`in`.web.replenishmentApi
import com.quickdrop.replenishment.adapter.out.inventory.ClientCredentialsTokens
import com.quickdrop.replenishment.adapter.out.inventory.InventoryStockLevels
import com.quickdrop.replenishment.adapter.out.messaging.OutboxRelay
import com.quickdrop.replenishment.adapter.out.persistence.Database
import com.quickdrop.replenishment.adapter.out.persistence.PostgresReplenishmentRepository
import com.quickdrop.replenishment.application.PurchaseOrderEvents
import com.quickdrop.replenishment.application.ReplenishmentService
import com.quickdrop.replenishment.config.Config
import com.quickdrop.replenishment.telemetry.Metrics
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import org.slf4j.LoggerFactory
import java.net.URI
import java.time.Clock
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Composition root: the only place that knows every concrete class. Builds the adapters, hands
 * them to the use cases, starts the Kafka consumer and the HTTP server, and stops them in order.
 */
fun main() {
    val log = LoggerFactory.getLogger("com.quickdrop.replenishment.Main")
    val cfg = Config.fromEnv()
    val metrics = Metrics()

    // --- outbound adapters ---
    val db = Database.connect(cfg.databaseUrl, cfg.databaseUser, cfg.databasePassword)
    db.migrate()
    val repo = PostgresReplenishmentRepository(db)

    val tokens = if (cfg.authEnabled) ClientCredentialsTokens(cfg.tokenUrl, cfg.clientId, cfg.clientSecret) else null
    val inventory = InventoryStockLevels.connect(cfg.inventoryAddress, tokens, cfg.inventoryDeadline)

    // --- application core ---
    val service = ReplenishmentService(repo, repo, repo, inventory, Clock.systemUTC())

    // --- inbound adapters ---
    val handler = StockEventHandler(service)
    val settings = ConsumerSettings(bootstrapServers = cfg.kafkaBootstrap)
    val consumer = KafkaStockConsumer(
        settings,
        handle = { metrics.stockEvent(handler.handle(it).name) },
        onDeadLetter = metrics::deadLetter,
    )
    val consumerThread = thread(name = "kafka-inventory-stock") { consumer.run() }

    // --- background worker: purchase order events from the outbox table to Kafka ---
    val relay = OutboxRelay(
        db, OutboxRelay.producer(cfg.kafkaBootstrap),
        topics = mapOf(PurchaseOrderEvents.AGGREGATE to "replenishment.purchase-orders"),
        onPublished = metrics::purchaseOrderEvent,
        onFailure = metrics::outboxFailure,
    )
    val relayThread = thread(name = "outbox-relay") { relay.run() }

    val jwks = JwkProviderBuilder(URI(cfg.jwksUrl).toURL())
        .cached(10, 24, TimeUnit.HOURS)     // keys are fetched once, not per request
        .rateLimited(10, 1, TimeUnit.MINUTES)
        .build()
    val server = embeddedServer(Netty, port = cfg.httpPort) {
        replenishmentApi(service, metrics.registry) {
            verifier(jwks, cfg.expectedIssuer) { acceptLeeway(30) }
        }
    }

    // Graceful shutdown on Ctrl+C or SIGTERM: stop taking work, finish what is running, close.
    Runtime.getRuntime().addShutdownHook(thread(start = false, name = "shutdown") {
        log.info("shutting down")
        consumer.stop()
        consumerThread.join(10_000)
        relay.stop()
        relayThread.join(10_000)
        server.stop(1_000, 5_000)
        inventory.close()
        db.close()
        log.info("stopped")
    })

    log.info("replenishment-service on port {} (auth {}, inventory {}, kafka {})",
        cfg.httpPort, cfg.authEnabled, cfg.inventoryAddress, cfg.kafkaBootstrap)
    server.start(wait = true)
}
