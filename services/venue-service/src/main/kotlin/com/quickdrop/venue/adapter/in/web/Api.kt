package com.quickdrop.venue.adapter.`in`.web

import com.quickdrop.venue.adapter.`in`.auth.Caller
import com.quickdrop.venue.adapter.`in`.auth.Roles.ADMIN
import com.quickdrop.venue.adapter.`in`.auth.Roles.COURIER
import com.quickdrop.venue.adapter.`in`.auth.Roles.CUSTOMER
import com.quickdrop.venue.adapter.`in`.auth.Roles.PICKER
import com.quickdrop.venue.adapter.`in`.auth.Roles.VENUE
import com.quickdrop.venue.application.AdminOnlyException
import com.quickdrop.venue.application.ConcurrentChangeException
import com.quickdrop.venue.application.MenuItemNotFoundException
import com.quickdrop.venue.application.NewMenuItem
import com.quickdrop.venue.application.NewVenue
import com.quickdrop.venue.application.NotStaffException
import com.quickdrop.venue.application.VenueNotFoundException
import com.quickdrop.venue.application.VenueService
import com.quickdrop.venue.domain.Cents
import com.quickdrop.venue.domain.GeoPoint
import com.quickdrop.venue.domain.VenueException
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
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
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
private val log = LoggerFactory.getLogger("com.quickdrop.venue.web")

/** Logged in, but without the role. Mapped to 403. */
class ForbiddenException(message: String) : RuntimeException(message)

/**
 * The REST API. Roles are checked here (who may knock); which restaurant a VENUE user may change
 * is decided in the core (VenueService), where it is unit tested.
 *
 *  - everyone logged in: list restaurants, read a menu
 *  - VENUE, ADMIN: my restaurants, open/close, menu changes, invite colleagues
 *  - ADMIN: add a restaurant
 */
fun Application.venueApi(
    service: VenueService,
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

    // RFC 9457 problem JSON, the same shape as every other service.
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            when (cause) {
                is BadRequestException, is IllegalArgumentException -> call.problem(HttpStatusCode.BadRequest, "Bad Request", cause.rootMessage())
                is ForbiddenException, is NotStaffException, is AdminOnlyException -> call.problem(HttpStatusCode.Forbidden, "Forbidden", cause.message!!)
                is VenueNotFoundException, is MenuItemNotFoundException -> call.problem(HttpStatusCode.NotFound, "Not found", cause.message!!)
                is ConcurrentChangeException -> call.problem(HttpStatusCode.Conflict, "Conflict", cause.message!!)
                is VenueException -> call.problem(HttpStatusCode.UnprocessableEntity, "Business rule violated", cause.message!!)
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
            route("/api/venues") {
                get {
                    call.requireRole(CUSTOMER, VENUE, ADMIN, PICKER, COURIER)
                    call.respond(io { service.venues() }.map(VenueDto::of))
                }
                post {
                    val caller = call.requireRole(ADMIN)
                    val b = call.receive<CreateVenueRequest>()
                    val venue = io { service.createVenue(caller.toActor(), NewVenue(b.name, b.cuisine, b.address, GeoPoint(b.lat, b.lng), b.prepMinutes)) }
                    call.response.headers.append(HttpHeaders.Location, "/api/venues/${venue.id}")
                    call.respond(HttpStatusCode.Created, VenueDto.of(venue))
                }
                // before /{venueId}, so "mine" is not read as an id
                get("/mine") {
                    val caller = call.requireRole(VENUE, ADMIN)
                    call.respond(io { service.myVenues(caller.toActor()) }.map(VenueDto::of))
                }

                route("/{venueId}") {
                    get {
                        call.requireRole(CUSTOMER, VENUE, ADMIN, PICKER, COURIER)
                        call.respond(VenueMenuDto.of(io { service.venueWithMenu(call.uuid("venueId")) }))
                    }
                    put("/open") {
                        val caller = call.requireRole(VENUE, ADMIN)
                        val open = call.receive<SetOpenRequest>().open
                        call.respond(VenueDto.of(io { service.setOpen(caller.toActor(), call.uuid("venueId"), open) }))
                    }
                    post("/invites") {
                        val caller = call.requireRole(VENUE, ADMIN)
                        val email = call.receive<InviteRequest>().email
                        io { service.invite(caller.toActor(), call.uuid("venueId"), email) }
                        call.respond(HttpStatusCode.NoContent)
                    }
                    post("/menu") {
                        val caller = call.requireRole(VENUE, ADMIN)
                        val b = call.receive<AddMenuItemRequest>()
                        val item = io { service.addMenuItem(caller.toActor(), call.uuid("venueId"), NewMenuItem(b.name, b.description, b.category, Cents(b.priceCents))) }
                        call.respond(HttpStatusCode.Created, MenuItemDto.of(item))
                    }
                    patch("/menu/{itemId}") {
                        val caller = call.requireRole(VENUE, ADMIN)
                        val b = call.receive<UpdateMenuItemRequest>()
                        val item = io {
                            service.updateMenuItem(caller.toActor(), call.uuid("venueId"), call.uuid("itemId"), b.priceCents?.let(::Cents), b.available)
                        }
                        call.respond(MenuItemDto.of(item))
                    }
                }
            }
        }
    }
}

/** JDBC would block Ktor's few event-loop threads; Dispatchers.IO is a pool made for waiting. */
private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

fun ApplicationCall.caller(): Caller {
    val principal = principal<JWTPrincipal>() ?: throw ForbiddenException("no caller")
    return Caller.of(principal.payload)
}

fun ApplicationCall.requireRole(vararg roles: String): Caller {
    val c = caller()
    if (roles.none { it in c.roles }) throw ForbiddenException("needs one of the roles: ${roles.joinToString()}")
    return c
}

private fun ApplicationCall.uuid(name: String): UUID =
    runCatching { UUID.fromString(parameters[name]) }.getOrElse { throw BadRequestException("$name must be a UUID") }

private suspend fun ApplicationCall.problem(status: HttpStatusCode, title: String, detail: String) {
    respondText(problemJson.encodeToString(Problem.serializer(), Problem(title, status.value, detail)), ContentType.parse("application/problem+json"), status)
}

private fun Throwable.rootMessage(): String {
    var t: Throwable = this
    while (t.cause != null && t.cause !== t) t = t.cause!!
    return t.message ?: this.message ?: "bad request"
}
