package com.quickdrop.catalog.adapter.`in`.web

import com.quickdrop.catalog.adapter.`in`.auth.Caller
import com.quickdrop.catalog.adapter.`in`.auth.Roles.ADMIN
import com.quickdrop.catalog.adapter.`in`.auth.Roles.CUSTOMER
import com.quickdrop.catalog.adapter.`in`.auth.Roles.PICKER
import com.quickdrop.catalog.application.CampaignNotFoundException
import com.quickdrop.catalog.application.CatalogService
import com.quickdrop.catalog.application.ConcurrentChangeException
import com.quickdrop.catalog.application.DuplicateSkuException
import com.quickdrop.catalog.application.ProductNotFoundException
import com.quickdrop.catalog.application.StorePriceNotFoundException
import com.quickdrop.catalog.domain.CatalogException
import com.quickdrop.catalog.domain.Cents
import com.quickdrop.catalog.domain.MarkdownRule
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
import io.ktor.server.routing.delete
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
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException
import java.util.UUID

private val problemJson = Json { encodeDefaults = true }
private val log = LoggerFactory.getLogger("com.quickdrop.catalog.web")

/** Logged in, but without the role. Mapped to 403. */
class ForbiddenException(message: String) : RuntimeException(message)

/**
 * The REST API for buyers (ADMIN) and for reading prices. [configureJwt] decides how tokens are
 * verified: Keycloak's keys in production, a test key in tests.
 *
 * Who may do what:
 *  - ADMIN: create products, set prices, create campaigns, edit markdown rules
 *  - ADMIN, PICKER, CUSTOMER: read products and prices
 *  - ADMIN, PICKER: read price history, campaigns and markdown rules
 */
fun Application.catalogApi(
    service: CatalogService,
    configureJwt: JWTAuthenticationProvider.Config.() -> Unit,
    registry: PrometheusMeterRegistry? = null, // null in tests: no metrics
) {
    if (registry != null) {
        // Times every request, tagged with the route TEMPLATE (/products/{productId}), not the id,
        // so the number of time series stays small. Also adds JVM memory, GC and thread metrics.
        install(MicrometerMetrics) {
            this.registry = registry
            // Histogram buckets, so Prometheus can compute p95 per route (histogram_quantile).
            distributionStatisticConfig = DistributionStatisticConfig.Builder().percentilesHistogram(true).build()
        }
    }

    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; explicitNulls = false })
    }

    // Same RFC 9457 problem shape and status codes as the other services.
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            when (cause) {
                is BadRequestException, is IllegalArgumentException, is DateTimeParseException ->
                    call.problem(HttpStatusCode.BadRequest, "Bad Request", cause.rootMessage())
                is ForbiddenException -> call.problem(HttpStatusCode.Forbidden, "Forbidden", cause.message!!)
                is ProductNotFoundException, is StorePriceNotFoundException, is CampaignNotFoundException ->
                    call.problem(HttpStatusCode.NotFound, "Not found", cause.message!!)
                is ConcurrentChangeException, is DuplicateSkuException ->
                    call.problem(HttpStatusCode.Conflict, "Conflict", cause.message!!)
                is CatalogException ->
                    call.problem(HttpStatusCode.UnprocessableEntity, "Business rule violated", cause.message!!)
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
            route("/api/catalog") {

                // ------------------------------------------------------------ products
                post("/products") {
                    call.requireRole(ADMIN)
                    val body = call.receive<CreateProductRequest>()
                    val product = io { service.createProduct(body.sku, body.name, body.category, body.shelfLifeDays) }
                    call.response.headers.append(HttpHeaders.Location, "/api/catalog/products/${product.id}")
                    call.respond(HttpStatusCode.Created, ProductDto.of(product))
                }
                get("/products") {
                    call.requireRole(ADMIN, PICKER, CUSTOMER)
                    val category = call.request.queryParameters["category"]
                    call.respond(io { service.products(category) }.map(ProductDto::of))
                }
                get("/products/{productId}") {
                    call.requireRole(ADMIN, PICKER, CUSTOMER)
                    call.respond(ProductDto.of(io { service.product(call.uuid("productId")) }))
                }

                // ------------------------------------------------------------ prices
                route("/stores/{storeId}/products/{productId}") {
                    get("/price") {
                        call.requireRole(ADMIN, PICKER, CUSTOMER)
                        call.respond(PriceDto.of(io { service.price(call.uuid("storeId"), call.uuid("productId")) }))
                    }
                    put("/price") {
                        call.requireRole(ADMIN)
                        val body = call.receive<SetPriceRequest>()
                        val store = call.uuid("storeId")
                        val product = call.uuid("productId")
                        io { service.setBasePrice(store, product, Cents(body.basePriceCents)) }
                        call.respond(PriceDto.of(io { service.price(store, product) }))
                    }
                    get("/price/history") {
                        call.requireRole(ADMIN, PICKER)
                        val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
                        call.respond(io { service.history(call.uuid("storeId"), call.uuid("productId"), limit) }.map(PriceChangeDto::of))
                    }
                }

                // ------------------------------------------------------------ campaigns
                post("/campaigns") {
                    call.requireRole(ADMIN)
                    val body = call.receive<CreateCampaignRequest>()
                    val campaign = io {
                        service.createCampaign(
                            body.name, uuid(body.productId, "productId"), body.storeId?.let { uuid(it, "storeId") },
                            body.discount(), instant(body.startsAt), instant(body.endsAt),
                        )
                    }
                    call.response.headers.append(HttpHeaders.Location, "/api/catalog/campaigns/${campaign.id}")
                    call.respond(HttpStatusCode.Created, CampaignDto.of(campaign))
                }
                get("/campaigns/{campaignId}") {
                    call.requireRole(ADMIN, PICKER)
                    call.respond(CampaignDto.of(io { service.campaign(call.uuid("campaignId")) }))
                }

                // ------------------------------------------------------------ markdown rules
                get("/markdown-rules") {
                    call.requireRole(ADMIN, PICKER)
                    call.respond(io { service.markdownRules() }.map(MarkdownRuleDto::of))
                }
                put("/markdown-rules/{category}/{days}") {
                    call.requireRole(ADMIN)
                    val body = call.receive<SetMarkdownRuleRequest>()
                    val rule = MarkdownRule(call.parameters["category"]!!, call.int("days"), body.discountPercent) // invalid → 422
                    io { service.setMarkdownRule(rule) }
                    call.respond(MarkdownRuleDto.of(rule.copy(category = rule.category.trim().lowercase())))
                }
                delete("/markdown-rules/{category}/{days}") {
                    call.requireRole(ADMIN)
                    val deleted = io { service.deleteMarkdownRule(call.parameters["category"]!!, call.int("days")) }
                    if (deleted) call.respond(HttpStatusCode.NoContent)
                    else call.problem(HttpStatusCode.NotFound, "Not found", "no such markdown rule")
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

private fun ApplicationCall.uuid(name: String): UUID = uuid(parameters[name] ?: throw BadRequestException("$name is missing"), name)

private fun ApplicationCall.int(name: String): Int =
    parameters[name]?.toIntOrNull() ?: throw BadRequestException("$name must be a whole number")

private fun uuid(raw: String, name: String): UUID =
    runCatching { UUID.fromString(raw) }.getOrElse { throw BadRequestException("$name must be a UUID") }

/** Accepts "2026-12-12T00:00:00Z" and "2026-12-12T00:00:00+02:00". */
private fun instant(raw: String): Instant = OffsetDateTime.parse(raw).toInstant()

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
