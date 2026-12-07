package com.quickdrop.catalog

import com.quickdrop.catalog.adapter.`in`.auth.Keycloak
import com.quickdrop.catalog.adapter.`in`.grpc.CatalogGrpcService
import com.quickdrop.catalog.adapter.`in`.grpc.JwtServerInterceptor
import com.quickdrop.catalog.adapter.`in`.kafka.ConsumerSettings
import com.quickdrop.catalog.adapter.`in`.kafka.InventoryEventHandler
import com.quickdrop.catalog.adapter.`in`.kafka.KafkaEventConsumer
import com.quickdrop.catalog.adapter.`in`.scheduler.RepricingJob
import com.quickdrop.catalog.adapter.`in`.web.catalogApi
import com.quickdrop.catalog.adapter.out.messaging.OutboxRelay
import com.quickdrop.catalog.adapter.out.persistence.Database
import com.quickdrop.catalog.adapter.out.persistence.PostgresCatalogRepository
import com.quickdrop.catalog.application.CatalogService
import com.quickdrop.catalog.application.PriceEvents
import com.quickdrop.catalog.config.Config
import com.quickdrop.catalog.telemetry.Metrics
import io.grpc.Grpc
import io.grpc.InsecureServerCredentials
import io.grpc.ServerInterceptors
import io.grpc.health.v1.HealthCheckResponse.ServingStatus
import io.grpc.protobuf.services.HealthStatusManager
import io.grpc.protobuf.services.ProtoReflectionService
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import org.slf4j.LoggerFactory
import java.net.BindException
import java.time.Clock
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Composition root: the only place that knows every concrete class. Builds the adapters, hands
 * them to the use cases, starts the doors (REST, gRPC) and the background workers, and stops
 * them in order.
 */
fun main() {
    val log = LoggerFactory.getLogger("com.quickdrop.catalog.Main")
    val cfg = Config.fromEnv()
    val clock = Clock.systemUTC()
    val metrics = Metrics()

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

    // --- security: one token check for REST and gRPC ---
    val tokenVerifier = Keycloak.verifier(Keycloak.jwks(cfg.jwksUrl), cfg.expectedIssuer)

    // --- inbound adapters ---
    val health = HealthStatusManager() // standard gRPC health check, no token needed
    @Suppress("DEPRECATION") // v1alpha reflection is what grpcurl and IntelliJ still use
    val grpcServer = Grpc.newServerBuilderForPort(cfg.grpcPort, InsecureServerCredentials.create())
        // The LAST interceptor runs first: metrics wraps the token check, so rejected calls are counted too.
        .addService(ServerInterceptors.intercept(CatalogGrpcService(service), JwtServerInterceptor(tokenVerifier), metrics.grpcInterceptor()))
        .addService(health.healthService)
        .addService(ProtoReflectionService.newInstance())
        .build()

    val http = embeddedServer(Netty, port = cfg.httpPort) {
        catalogApi(service, { verifier(tokenVerifier) }, metrics.registry)
    }

    val handler = InventoryEventHandler(service)
    val consumer = KafkaEventConsumer(
        ConsumerSettings(bootstrapServers = cfg.kafkaBootstrap),
        handle = { metrics.inventoryEvent(handler.handle(it).name) },
        onDeadLetter = metrics::deadLetter,
    )
    val repricing = RepricingJob(service, clock, cfg.repricingInterval, onRepriced = metrics::repriced)
    val relay = OutboxRelay(
        db, OutboxRelay.producer(cfg.kafkaBootstrap),
        topics = mapOf(PriceEvents.AGGREGATE to "catalog.prices"),
        onPublished = metrics::priceEvent,
        onFailure = metrics::outboxFailure,
    )

    // Ports first: if one is taken, stop now instead of running as a half-dead process.
    try {
        grpcServer.start()
        http.start(wait = false)
    } catch (e: Exception) {
        val busy = generateSequence(e as Throwable) { it.cause }.any { it is BindException }
        log.error(if (busy) "port {} or {} is already in use" else "could not start the servers ({} / {})", cfg.httpPort, cfg.grpcPort, e)
        grpcServer.shutdownNow()
        db.close()
        exitProcess(1)
    }
    health.setStatus("", ServingStatus.SERVING)

    val consumerThread = thread(name = "kafka-inventory-stock") { consumer.run() }
    val repricingThread = thread(name = "repricing") { repricing.run() }
    val relayThread = thread(name = "outbox-relay") { relay.run() }

    // Graceful shutdown on Ctrl+C or SIGTERM: stop taking work, finish what is running, close.
    Runtime.getRuntime().addShutdownHook(thread(start = false, name = "shutdown") {
        log.info("shutting down")
        health.enterTerminalState() // NOT_SERVING: load balancers stop sending calls
        grpcServer.shutdown()
        http.stop(1_000, 5_000)
        grpcServer.awaitTermination(5, TimeUnit.SECONDS)
        consumer.stop()
        repricing.stop()
        relay.stop()
        consumerThread.join(10_000)
        repricingThread.interrupt() // it may be sleeping for a whole interval
        repricingThread.join(10_000)
        relayThread.join(10_000)
        db.close()
        log.info("stopped")
    })

    log.info("catalog-service: HTTP {}, gRPC {}, kafka {}, store time zone {}",
        cfg.httpPort, cfg.grpcPort, cfg.kafkaBootstrap, cfg.storeZone)
    grpcServer.awaitTermination()
}
