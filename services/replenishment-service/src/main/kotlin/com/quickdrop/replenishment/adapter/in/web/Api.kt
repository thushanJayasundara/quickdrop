package com.quickdrop.replenishment.adapter.`in`.web

import com.auth0.jwt.interfaces.Payload
import com.quickdrop.replenishment.adapter.out.inventory.StockUnavailableException
import com.quickdrop.replenishment.application.ConcurrentChangeException
import com.quickdrop.replenishment.application.PurchaseOrderNotFoundException
import com.quickdrop.replenishment.application.ReplenishmentService
import com.quickdrop.replenishment.domain.PurchaseOrderStatus
import com.quickdrop.replenishment.domain.ReplenishmentException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTAuthenticationProvider
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.auth.principal
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.util.UUID

private const val ADMIN = "ADMIN"
private const val PICKER = "PICKER"

private val problemJson = Json { encodeDefaults = true }
private val log = LoggerFactory.getLogger("com.quickdrop.replenishment.web")

/** Thrown when the caller is logged in but lacks the role. Mapped to 403. */
class ForbiddenException(message: String) : RuntimeException(message)

/** The caller, from the verified Keycloak token. */
data class Caller(val subject: String, val roles: Set<String>)

/**
 * The REST API for buyers and the store team. [configureJwt] decides how tokens are verified:
 * Keycloak's JWKS keys in production, a test key in tests.
 */
fun Application.replenishmentApi(
    service: ReplenishmentService,
    registry: PrometheusMeterRegistry? = null, // null in tests: no metrics
    configureJwt: JWTAuthenticationProvider.Config.() -> Unit,
) {
    if (registry != null) {
        // Times every request, tagged with the route TEMPLATE (/purchase-orders/{id}), not the id,
        // so the number of time series stays small. Also adds JVM memory, GC and thread metrics.
        install(MicrometerMetrics) {
            this.registry = registry
            // Publish histogram buckets, so Prometheus can compute p95 per route (histogram_quantile).
            // Micrometer leaves them off by default to keep the number of time series small.
            distributionStatisticConfig = DistributionStatisticConfig.Builder().percentilesHistogram(true).build()
        }
    }

    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; explicitNulls = false })
    }

    // Same RFC 9457 problem shape and status codes as user-service, inventory and fulfillment.
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            when (cause) {
                is BadRequestException, is IllegalArgumentException ->
                    call.problem(HttpStatusCode.BadRequest, "Bad Request", cause.rootMessage())
                is ForbiddenException -> call.problem(HttpStatusCode.Forbidden, "Forbidden", cause.message!!)
                is PurchaseOrderNotFoundException -> call.problem(HttpStatusCode.NotFound, "Not found", cause.message!!)
                is ReplenishmentException.InvalidTransition, is ConcurrentChangeException ->
                    call.problem(HttpStatusCode.Conflict, "Conflict", cause.message!!)
                is ReplenishmentException ->
                    call.problem(HttpStatusCode.UnprocessableEntity, "Business rule violated", cause.message!!)
                is StockUnavailableException -> {
                    call.response.headers.append(HttpHeaders.RetryAfter, "2")
                    call.problem(HttpStatusCode.ServiceUnavailable, "Service Unavailable", "inventory is not available, try again")
                }
                else -> {
                    log.error("internal error", cause)
                    call.problem(HttpStatusCode.InternalServerError, "Internal Server Error", "internal error")
                }
            }
        }
    }

    install(Authentication) {
        jwt("keycloak") {
            configureJwt()
            validate { credential -> JWTPrincipal(credential.payload) }
            challenge { _, _ -> call.problem(HttpStatusCode.Unauthorized, "Unauthorized", "missing, invalid or expired token") }
        }
    }

    routing {
        get("/healthz") { call.respond(mapOf("status" to "UP")) } // public: Docker and Kubernetes call it
        if (registry != null) {
            get("/metrics") { call.respondText(registry.scrape()) } // public: Prometheus scrapes it
        }

        authenticate("keycloak") {
            route("/api/replenishment") {

                get("/stores/{storeId}/purchase-orders") {
                    call.requireRole(ADMIN, PICKER)
                    val store = call.uuid("storeId")
                    val status = call.request.queryParameters["status"]?.let {
                        runCatching { PurchaseOrderStatus.valueOf(it.uppercase()) }
                            .getOrElse { throw BadRequestException("status must be one of ${PurchaseOrderStatus.entries}") }
                    }
                    val orders = io { service.list(store, status) }
                    call.respond(orders.map(PurchaseOrderDto::of))
                }

                get("/purchase-orders/{id}") {
                    call.requireRole(ADMIN, PICKER)
                    call.respond(PurchaseOrderDto.of(io { service.find(call.uuid("id")) }))
                }

                post("/purchase-orders/{id}/approve") {
                    val buyer = call.requireRole(ADMIN)
                    val body = if (call.hasBody()) call.receive<ApproveRequest>() else ApproveRequest()
                    call.respond(PurchaseOrderDto.of(io { service.approve(call.uuid("id"), buyer.subject, body.quantity) }))
                }

                post("/purchase-orders/{id}/cancel") {
                    val buyer = call.requireRole(ADMIN)
                    call.respond(PurchaseOrderDto.of(io { service.cancel(call.uuid("id"), buyer.subject) }))
                }

                route("/stores/{storeId}/products/{productId}") {
                    get("/policy") {
                        call.requireRole(ADMIN, PICKER)
                        val policy = io { service.policy(call.uuid("storeId"), call.uuid("productId")) }
                            ?: return@get call.problem(HttpStatusCode.NotFound, "Not found", "no reorder policy for this product")
                        call.respond(PolicyDto.of(policy))
                    }

                    put("/policy") {
                        call.requireRole(ADMIN)
                        val policy = call.receive<PolicyDto>().toDomain() // invalid values → 422 from the domain
                        io { service.setPolicy(call.uuid("storeId"), call.uuid("productId"), policy) }
                        call.respond(PolicyDto.of(policy))
                    }

                    // Runs the decision now (the Kafka consumer does this after every sale).
                    post("/check") {
                        call.requireRole(ADMIN)
                        val po = io { service.check(call.uuid("storeId"), call.uuid("productId")) }
                        if (po == null) call.respond(HttpStatusCode.NoContent) else call.respond(HttpStatusCode.Created, PurchaseOrderDto.of(po))
                    }
                }
            }
        }
    }
}

/**
 * JDBC and the blocking gRPC stub would block Ktor's few event-loop threads. Dispatchers.IO is a
 * thread pool made for waiting on I/O, so the event loop stays free for other requests.
 */
private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

fun ApplicationCall.caller(): Caller {
    val payload: Payload = principal<JWTPrincipal>()?.payload ?: throw ForbiddenException("no caller")
    @Suppress("UNCHECKED_CAST")
    val roles = (payload.getClaim("realm_access").asMap()?.get("roles") as? List<Any?>)
        ?.filterIsInstance<String>()?.toSet() ?: emptySet()
    return Caller(payload.subject ?: "", roles)
}

fun ApplicationCall.requireRole(vararg roles: String): Caller {
    val c = caller()
    if (roles.none { it in c.roles }) throw ForbiddenException("needs one of the roles: ${roles.joinToString()}")
    return c
}

private fun ApplicationCall.uuid(name: String): UUID {
    val raw = parameters[name] ?: throw BadRequestException("$name is missing")
    return runCatching { UUID.fromString(raw) }.getOrElse { throw BadRequestException("$name must be a UUID") }
}

private fun ApplicationCall.hasBody(): Boolean = (request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L) > 0L

private suspend fun ApplicationCall.problem(status: HttpStatusCode, title: String, detail: String) {
    respondText(
        problemJson.encodeToString(Problem.serializer(), Problem(title, status.value, detail)),
        ContentType.parse("application/problem+json"),
        status,
    )
}

private fun Throwable.rootMessage(): String {
    var t: Throwable = this
    while (t.cause != null && t.cause !== t) t = t.cause!!
    return t.message ?: this.message ?: "bad request"
}
