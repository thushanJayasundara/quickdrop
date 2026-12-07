package com.quickdrop.order.adapter.`in`.web

import com.quickdrop.order.adapter.`in`.auth.Caller
import com.quickdrop.order.adapter.`in`.auth.Roles.ADMIN
import com.quickdrop.order.adapter.`in`.auth.Roles.CUSTOMER
import com.quickdrop.order.adapter.`in`.auth.Roles.VENUE
import com.quickdrop.order.application.Actor
import com.quickdrop.order.application.Basket
import com.quickdrop.order.application.ConcurrentChangeException
import com.quickdrop.order.application.NotAllowedException
import com.quickdrop.order.application.OrderExistsException
import com.quickdrop.order.application.OrderNotFoundException
import com.quickdrop.order.application.RestaurantOrderService
import com.quickdrop.order.application.UnknownVenueException
import com.quickdrop.order.application.VenueUnavailableException
import com.quickdrop.order.domain.DeliveryAddress
import com.quickdrop.order.domain.GeoPoint
import com.quickdrop.order.domain.OrderException
import com.quickdrop.order.domain.OrderStatus
import com.quickdrop.order.domain.Wanted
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
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.util.UUID

private val problemJson = Json { encodeDefaults = true }
private val log = LoggerFactory.getLogger("com.quickdrop.order.web")

/** Logged in, but without the role. Mapped to 403. */
class ForbiddenException(message: String) : RuntimeException(message)

/**
 * The REST API for customers and kitchens. Roles are checked here (who may knock); WHICH orders
 * a customer or a kitchen may touch is decided in RestaurantOrderService, where it is unit tested.
 */
fun Application.orderApi(
    service: RestaurantOrderService,
    configureJwt: JWTAuthenticationProvider.Config.() -> Unit,
    registry: PrometheusMeterRegistry? = null, // null in tests: no metrics
) {
    if (registry != null) {
        install(MicrometerMetrics) {
            this.registry = registry
            distributionStatisticConfig = DistributionStatisticConfig.Builder().percentilesHistogram(true).build()
        }
    }

    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; explicitNulls = false })
    }

    // RFC 9457 problem JSON, the same shape and codes as the other services.
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            when (cause) {
                is BadRequestException, is IllegalArgumentException -> call.problem(HttpStatusCode.BadRequest, "Bad Request", cause.rootMessage())
                is ForbiddenException, is NotAllowedException -> call.problem(HttpStatusCode.Forbidden, "Forbidden", cause.message!!)
                is OrderNotFoundException -> call.problem(HttpStatusCode.NotFound, "Not found", "order not found")
                is OrderExistsException, is ConcurrentChangeException,
                is OrderException.InvalidTransition, is OrderException.CourierNotAtDoor ->
                    call.problem(HttpStatusCode.Conflict, "Conflict", cause.message!!)
                is OrderException, is UnknownVenueException ->
                    call.problem(HttpStatusCode.UnprocessableEntity, "Business rule violated", cause.message!!)
                is VenueUnavailableException -> {
                    call.response.headers.append(HttpHeaders.RetryAfter, "2")
                    call.problem(HttpStatusCode.ServiceUnavailable, "Service Unavailable", cause.message!!)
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
            route("/api/restaurant-orders") {
                // the cart's price preview: same rules as placing, nothing saved
                post("/quote") {
                    val actor = call.actor(CUSTOMER)
                    val b = call.receive<BasketRequest>()
                    call.respond(QuoteDto.of(io { service.quote(actor, basket(b.venueId, b.items, b.delivery)) }))
                }
                post {
                    val actor = call.actor(CUSTOMER)
                    val b = call.receive<PlaceOrderRequest>()
                    val orderId = b.orderId?.let { uuid(it, "orderId") }
                    val order = io { service.place(actor, orderId, basket(b.venueId, b.items, b.delivery)) }
                    call.response.headers.append(HttpHeaders.Location, "/api/restaurant-orders/${order.id}")
                    call.respond(HttpStatusCode.Created, OrderDto.of(order))
                }
                get("/mine") {
                    val actor = call.actor(CUSTOMER, ADMIN)
                    call.respond(io { service.myOrders(actor) }.map(OrderDto::of))
                }
                // the kitchen screen: ?status=PLACED,ACCEPTED (default: every open status)
                get("/venues/{venueId}") {
                    val actor = call.actor(VENUE, ADMIN)
                    val statuses = call.request.queryParameters["status"]?.split(",")?.filter { it.isNotBlank() }
                        ?.map { runCatching { OrderStatus.valueOf(it.trim().uppercase()) }.getOrElse { throw BadRequestException("unknown status $it") } }
                        ?.toSet().orEmpty()
                    call.respond(io { service.kitchen(actor, call.uuid("venueId"), statuses) }.map(OrderDto::of))
                }

                route("/{orderId}") {
                    get {
                        val actor = call.actor(CUSTOMER, VENUE, ADMIN)
                        call.respond(OrderDto.of(io { service.order(actor, call.uuid("orderId")) }))
                    }
                    post("/accept") { kitchen { a, id -> service.accept(a, id) } }
                    post("/ready") { kitchen { a, id -> service.markReady(a, id) } }
                    post("/hand-over") { kitchen { a, id -> service.handOver(a, id) } }
                    post("/reject") {
                        val reason = call.receive<ReasonRequest>().reason
                        kitchen { a, id -> service.reject(a, id, reason) }
                    }
                    post("/cancel") {
                        val actor = call.actor(CUSTOMER, ADMIN)
                        val reason = call.receive<ReasonRequest>().reason
                        call.respond(OrderDto.of(io { service.cancel(actor, call.uuid("orderId"), reason) }))
                    }
                }
            }
        }
    }
}

private suspend fun io.ktor.server.routing.RoutingContext.kitchen(action: (Actor, UUID) -> com.quickdrop.order.domain.RestaurantOrder) {
    val actor = call.actor(VENUE, ADMIN)
    val id = call.uuid("orderId")
    call.respond(OrderDto.of(io { action(actor, id) }))
}

private fun basket(venueId: String, items: List<WantedDto>, delivery: AddressDto) = Basket(
    venueId = uuid(venueId, "venueId"),
    items = items.map { Wanted(uuid(it.menuItemId, "menuItemId"), it.quantity) },
    delivery = DeliveryAddress(delivery.address, GeoPoint(delivery.lat, delivery.lng)),
)

/** JDBC and blocking gRPC would block Ktor's few event-loop threads; Dispatchers.IO is a pool made for waiting. */
private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

/**
 * The verified caller with one of [roles], as the core's Actor. The raw token (already verified by
 * the JWT plugin) travels along as the caller's credentials for venue-service.
 */
fun ApplicationCall.actor(vararg roles: String): Actor {
    val principal = principal<JWTPrincipal>() ?: throw ForbiddenException("no caller")
    val caller = Caller.of(principal.payload)
    if (roles.none { it in caller.roles }) throw ForbiddenException("needs one of the roles: ${roles.joinToString()}")
    val token = request.headers[HttpHeaders.Authorization]?.substringAfter(' ')?.trim()
        ?: throw ForbiddenException("no bearer token")
    return caller.toActor(token)
}

private fun ApplicationCall.uuid(name: String): UUID = uuid(parameters[name] ?: throw BadRequestException("$name is missing"), name)

private fun uuid(raw: String, name: String): UUID =
    runCatching { UUID.fromString(raw) }.getOrElse { throw BadRequestException("$name must be a UUID") }

private suspend fun ApplicationCall.problem(status: HttpStatusCode, title: String, detail: String) {
    respondText(problemJson.encodeToString(Problem.serializer(), Problem(title, status.value, detail)), ContentType.parse("application/problem+json"), status)
}

private fun Throwable.rootMessage(): String {
    var t: Throwable = this
    while (t.cause != null && t.cause !== t) t = t.cause!!
    return t.message ?: this.message ?: "bad request"
}
