package com.quickdrop.order

import com.quickdrop.order.adapter.`in`.auth.Keycloak
import com.quickdrop.order.adapter.`in`.kafka.ConsumerSettings
import com.quickdrop.order.adapter.`in`.kafka.CourierEventHandler
import com.quickdrop.order.adapter.`in`.kafka.KafkaEventConsumer
import com.quickdrop.order.adapter.`in`.web.orderApi
import com.quickdrop.order.adapter.out.messaging.OutboxRelay
import com.quickdrop.order.adapter.out.persistence.Database
import com.quickdrop.order.adapter.out.persistence.PostgresOrderRepository
import com.quickdrop.order.adapter.out.venue.VenueGrpcClient
import com.quickdrop.order.application.OrderEvents
import com.quickdrop.order.application.RestaurantOrderService
import com.quickdrop.order.config.Config
import com.quickdrop.order.telemetry.Metrics
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import org.slf4j.LoggerFactory
import java.net.BindException
import java.time.Clock
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Composition root: builds the adapters, hands them to the use cases, starts REST and the Kafka workers. */
fun main() {
    val log = LoggerFactory.getLogger("com.quickdrop.order.Main")
    val cfg = Config.fromEnv()
    val metrics = Metrics()

    val db = try {
        Database.connect(cfg.databaseUrl, cfg.databaseUser, cfg.databasePassword).also { it.migrate() }
    } catch (e: Exception) {
        log.error("database not reachable at {}: {}", cfg.databaseUrl, e.message)
        exitProcess(1) // fail fast: a half-started service is worse than none
    }
    val venueChannel = VenueGrpcClient.channel(cfg.venueGrpcAddr) // connects lazily: venue-service may start later
    val service = RestaurantOrderService(PostgresOrderRepository(db), VenueGrpcClient(venueChannel, cfg.venueDeadline), Clock.systemUTC())

    val tokenVerifier = Keycloak.verifier(Keycloak.jwks(cfg.jwksUrl), cfg.expectedIssuer)
    val http = embeddedServer(Netty, port = cfg.httpPort) {
        orderApi(service, { verifier(tokenVerifier) }, metrics.registry)
    }

    // Kafka: our events out (outbox → restaurant.orders), courier news in (courier.dispatch).
    val relay = OutboxRelay(
        db, OutboxRelay.producer(cfg.kafkaBootstrap),
        topics = mapOf(OrderEvents.AGGREGATE to "restaurant.orders"),
        interval = cfg.outboxInterval,
        onPublished = metrics::orderEvent,
        onFailure = metrics::outboxFailure,
    )
    val handler = CourierEventHandler(service)
    val consumer = KafkaEventConsumer(
        ConsumerSettings(bootstrapServers = cfg.kafkaBootstrap),
        handle = { metrics.courierEvent(handler.handle(it).name) },
        onDeadLetter = metrics::deadLetter,
    )

    try {
        http.start(wait = false)
    } catch (e: Exception) {
        val busy = generateSequence(e as Throwable) { it.cause }.any { it is BindException }
        log.error(if (busy) "port {} is already in use" else "could not start HTTP on {}", cfg.httpPort, e)
        venueChannel.shutdownNow()
        db.close()
        exitProcess(1)
    }

    val relayThread = thread(name = "outbox-relay") { relay.run() }
    val consumerThread = thread(name = "kafka-courier-dispatch") { consumer.run() }

    Runtime.getRuntime().addShutdownHook(thread(start = false, name = "shutdown") {
        log.info("shutting down")
        http.stop(1_000, 5_000)
        consumer.stop()
        relay.stop()
        consumerThread.join(10_000)
        relayThread.join(10_000)
        venueChannel.shutdown().awaitTermination(5, TimeUnit.SECONDS)
        db.close()
        log.info("stopped")
    })

    log.info("order-service: HTTP {}, venue-service at {}, kafka {}", cfg.httpPort, cfg.venueGrpcAddr, cfg.kafkaBootstrap)
    Thread.currentThread().join() // the HTTP server runs on its own threads; keep main alive
}
