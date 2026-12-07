package com.quickdrop.order

import com.quickdrop.order.adapter.`in`.auth.Keycloak
import com.quickdrop.order.adapter.`in`.web.orderApi
import com.quickdrop.order.adapter.out.persistence.Database
import com.quickdrop.order.adapter.out.persistence.PostgresOrderRepository
import com.quickdrop.order.adapter.out.venue.VenueGrpcClient
import com.quickdrop.order.application.RestaurantOrderService
import com.quickdrop.order.config.Config
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.slf4j.LoggerFactory
import java.net.BindException
import java.time.Clock
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Composition root: builds the adapters, hands them to the use cases, starts the REST API. */
fun main() {
    val log = LoggerFactory.getLogger("com.quickdrop.order.Main")
    val cfg = Config.fromEnv()
    val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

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
        orderApi(service, { verifier(tokenVerifier) }, registry)
    }

    try {
        http.start(wait = false)
    } catch (e: Exception) {
        val busy = generateSequence(e as Throwable) { it.cause }.any { it is BindException }
        log.error(if (busy) "port {} is already in use" else "could not start HTTP on {}", cfg.httpPort, e)
        venueChannel.shutdownNow()
        db.close()
        exitProcess(1)
    }

    Runtime.getRuntime().addShutdownHook(thread(start = false, name = "shutdown") {
        log.info("shutting down")
        http.stop(1_000, 5_000)
        venueChannel.shutdown().awaitTermination(5, TimeUnit.SECONDS)
        db.close()
        log.info("stopped")
    })

    log.info("order-service: HTTP {}, venue-service at {}", cfg.httpPort, cfg.venueGrpcAddr)
    Thread.currentThread().join() // the HTTP server runs on its own threads; keep main alive
}
