package com.quickdrop.venue

import com.quickdrop.venue.adapter.`in`.auth.Keycloak
import com.quickdrop.venue.adapter.`in`.grpc.JwtServerInterceptor
import com.quickdrop.venue.adapter.`in`.grpc.VenueGrpcService
import com.quickdrop.venue.adapter.`in`.web.venueApi
import com.quickdrop.venue.adapter.out.persistence.Database
import com.quickdrop.venue.adapter.out.persistence.PostgresVenueRepository
import com.quickdrop.venue.application.VenueService
import com.quickdrop.venue.config.Config
import com.quickdrop.venue.telemetry.Metrics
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
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/** Composition root: builds the adapters, hands them to the use cases, starts REST and gRPC. */
fun main() {
    val log = LoggerFactory.getLogger("com.quickdrop.venue.Main")
    val cfg = Config.fromEnv()
    val metrics = Metrics()

    val db = try {
        Database.connect(cfg.databaseUrl, cfg.databaseUser, cfg.databasePassword).also { it.migrate() }
    } catch (e: Exception) {
        log.error("database not reachable at {}: {}", cfg.databaseUrl, e.message)
        exitProcess(1) // fail fast: a half-started service is worse than none
    }
    val repo = PostgresVenueRepository(db)
    val service = VenueService(repo, repo, repo)

    // one token check for both doors
    val tokenVerifier = Keycloak.verifier(Keycloak.jwks(cfg.jwksUrl), cfg.expectedIssuer)

    val health = HealthStatusManager()
    @Suppress("DEPRECATION") // v1alpha reflection is what grpcurl and IntelliJ still use
    val grpcServer = Grpc.newServerBuilderForPort(cfg.grpcPort, InsecureServerCredentials.create())
        // the LAST interceptor runs first: metrics wraps the token check, so rejected calls are counted too
        .addService(ServerInterceptors.intercept(VenueGrpcService(service), JwtServerInterceptor(tokenVerifier), metrics.grpcInterceptor()))
        .addService(health.healthService)
        .addService(ProtoReflectionService.newInstance())
        .build()

    val http = embeddedServer(Netty, port = cfg.httpPort) {
        venueApi(service, { verifier(tokenVerifier) }, metrics.registry)
    }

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

    Runtime.getRuntime().addShutdownHook(thread(start = false, name = "shutdown") {
        log.info("shutting down")
        health.enterTerminalState()
        grpcServer.shutdown()
        http.stop(1_000, 5_000)
        grpcServer.awaitTermination(5, TimeUnit.SECONDS)
        db.close()
        log.info("stopped")
    })

    log.info("venue-service: HTTP {}, gRPC {}", cfg.httpPort, cfg.grpcPort)
    grpcServer.awaitTermination()
}
