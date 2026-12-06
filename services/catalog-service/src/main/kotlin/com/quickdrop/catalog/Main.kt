package com.quickdrop.catalog

import com.quickdrop.catalog.adapter.`in`.kafka.ConsumerSettings
import com.quickdrop.catalog.adapter.`in`.kafka.InventoryEventHandler
import com.quickdrop.catalog.adapter.`in`.kafka.KafkaEventConsumer
import com.quickdrop.catalog.adapter.`in`.scheduler.RepricingJob
import com.quickdrop.catalog.adapter.out.messaging.OutboxRelay
import com.quickdrop.catalog.adapter.out.persistence.Database
import com.quickdrop.catalog.adapter.out.persistence.PostgresCatalogRepository
import com.quickdrop.catalog.application.CatalogService
import com.quickdrop.catalog.application.PriceEvents
import com.quickdrop.catalog.config.Config
import org.slf4j.LoggerFactory
import java.time.Clock
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Composition root: the only place that knows every concrete class. C3 runs the background
 * parts (Kafka consumer, outbox relay, repricing job); the REST and gRPC servers come in C4.
 */
fun main() {
    val log = LoggerFactory.getLogger("com.quickdrop.catalog.Main")
    val cfg = Config.fromEnv()
    val clock = Clock.systemUTC()

    // --- outbound adapters ---
    val db = try {
        Database.connect(cfg.databaseUrl, cfg.databaseUser, cfg.databasePassword).also { it.migrate() }
    } catch (e: Exception) {
        log.error("database not reachable at {}: {}", cfg.databaseUrl, e.message)
        exitProcess(1) // fail fast: a half-started service is worse than none
    }
    val repo = PostgresCatalogRepository(db)

    // --- application core ---
    val service = CatalogService(repo, repo, repo, repo, repo, clock, cfg.storeZone)

    // --- inbound adapters ---
    val handler = InventoryEventHandler(service)
    val consumer = KafkaEventConsumer(ConsumerSettings(bootstrapServers = cfg.kafkaBootstrap), handle = { handler.handle(it) })
    val consumerThread = thread(name = "kafka-inventory-stock") { consumer.run() }

    val repricing = RepricingJob(service, clock, cfg.repricingInterval)
    val repricingThread = thread(name = "repricing") { repricing.run() }

    // --- background worker: PriceChanged events from the outbox table to Kafka ---
    val relay = OutboxRelay(db, OutboxRelay.producer(cfg.kafkaBootstrap), topics = mapOf(PriceEvents.AGGREGATE to "catalog.prices"))
    val relayThread = thread(name = "outbox-relay") { relay.run() }

    // Graceful shutdown on Ctrl+C or SIGTERM: stop taking work, finish what is running, close.
    val stopped = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(thread(start = false, name = "shutdown") {
        log.info("shutting down")
        consumer.stop()
        repricing.stop()
        relay.stop()
        consumerThread.join(10_000)
        repricingThread.interrupt() // it may be sleeping for a whole interval
        repricingThread.join(10_000)
        relayThread.join(10_000)
        db.close()
        log.info("stopped")
        stopped.countDown()
    })

    log.info("catalog-service started (kafka {}, store time zone {})", cfg.kafkaBootstrap, cfg.storeZone)
    stopped.await() // C4 replaces this with the HTTP server's wait
}
