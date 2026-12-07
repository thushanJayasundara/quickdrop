package com.quickdrop.catalog.adapter.`in`.web

import com.quickdrop.catalog.adapter.`in`.auth.TestTokens
import com.quickdrop.catalog.application.CatalogService
import com.quickdrop.catalog.application.InMemoryCatalog
import com.quickdrop.catalog.application.MutableClock
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The real Ktor app in memory, with tokens signed by a test key. */
class ApiTest {
    private val clock = MutableClock(Instant.parse("2026-12-06T10:00:00Z")) // 12:00 in Helsinki
    private val repo = InMemoryCatalog()
    private val service = CatalogService(repo, repo, repo, repo, repo, clock)
    private val store = UUID.randomUUID()

    private val admin = TestTokens.token("ADMIN", subject = "buyer-1")
    private val picker = TestTokens.token("PICKER")
    private val customer = TestTokens.token("CUSTOMER")

    private fun api(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { catalogApi(service, { verifier(TestTokens.verifier) }) }
        block()
    }

    private suspend fun ApplicationTestBuilder.send(
        method: String, path: String, token: String?, body: String? = null,
    ): HttpResponse {
        val setup: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
            if (token != null) bearerAuth(token)
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }
        return when (method) {
            "GET" -> client.get(path, setup)
            "POST" -> client.post(path, setup)
            "PUT" -> client.put(path, setup)
            "DELETE" -> client.delete(path, setup)
            else -> error(method)
        }
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun ApplicationTestBuilder.createMilk(): String {
        val r = send("POST", "/api/catalog/products", admin, """{"sku":"MILK-1L","name":"Milk 1 l","category":"Dairy","shelfLifeDays":10}""")
        assertEquals(HttpStatusCode.Created, r.status)
        return r.json()["id"]!!.jsonPrimitive.content
    }

    @Test
    fun `a buyer creates a product, sets a price and everyone can read it`() = api {
        val milk = createMilk()
        val put = send("PUT", "/api/catalog/stores/$store/products/$milk/price", admin, """{"basePriceCents":249}""")
        assertEquals(HttpStatusCode.OK, put.status)

        val price = send("GET", "/api/catalog/stores/$store/products/$milk/price", customer)
        assertEquals(HttpStatusCode.OK, price.status)
        val body = price.json()
        assertEquals("249", body["priceCents"]!!.jsonPrimitive.content)
        assertEquals("Milk 1 l", body["name"]!!.jsonPrimitive.content)
        assertEquals("BASE", body["source"]!!.jsonPrimitive.content)
        assertTrue("wasPriceCents" !in body) // null fields are left out (explicitNulls = false)

        val history = send("GET", "/api/catalog/stores/$store/products/$milk/price/history", picker)
        assertEquals(1, Json.parseToJsonElement(history.bodyAsText()).jsonArray.size)
    }

    @Test
    fun `a campaign over the REST API changes the price at once`() = api {
        val milk = createMilk()
        send("PUT", "/api/catalog/stores/$store/products/$milk/price", admin, """{"basePriceCents":249}""")
        val r = send("POST", "/api/catalog/campaigns", admin,
            """{"name":"Weekend","productId":"$milk","percentOff":20,"startsAt":"2026-12-06T12:00:00+02:00","endsAt":"2026-12-08T00:00:00Z"}""")
        assertEquals(HttpStatusCode.Created, r.status)
        assertTrue(r.headers["Location"]!!.startsWith("/api/catalog/campaigns/"))

        val price = send("GET", "/api/catalog/stores/$store/products/$milk/price", customer).json()
        assertEquals("199", price["priceCents"]!!.jsonPrimitive.content)
        assertEquals("campaign: Weekend", price["label"]!!.jsonPrimitive.content)
    }

    @Test
    fun `markdown rules can be set, listed and deleted`() = api {
        assertEquals(HttpStatusCode.OK, send("PUT", "/api/catalog/markdown-rules/Dairy/2", admin, """{"discountPercent":30}""").status)
        val rules = Json.parseToJsonElement(send("GET", "/api/catalog/markdown-rules", picker).bodyAsText()).jsonArray
        assertEquals("dairy", rules.single().jsonObject["category"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.NoContent, send("DELETE", "/api/catalog/markdown-rules/dairy/2", admin).status)
        assertEquals(HttpStatusCode.NotFound, send("DELETE", "/api/catalog/markdown-rules/dairy/2", admin).status)
    }

    @Test
    fun `who may do what`() = api {
        val milk = createMilk()
        assertEquals(HttpStatusCode.Unauthorized, send("GET", "/api/catalog/products", token = null).status)
        assertEquals(HttpStatusCode.Unauthorized, send("GET", "/api/catalog/products", TestTokens.token("ADMIN", signedByUs = false)).status)
        assertEquals(HttpStatusCode.Forbidden,
            send("PUT", "/api/catalog/stores/$store/products/$milk/price", customer, """{"basePriceCents":1}""").status)
        assertEquals(HttpStatusCode.Forbidden,
            send("POST", "/api/catalog/products", picker, """{"sku":"X","name":"X","category":"x"}""").status)
        assertEquals(HttpStatusCode.Forbidden, send("GET", "/api/catalog/markdown-rules", customer).status)
        assertEquals(HttpStatusCode.OK, send("GET", "/api/catalog/products", customer).status)
        assertEquals(HttpStatusCode.OK, send("GET", "/healthz", token = null).status)
    }

    @Test
    fun `errors come back as problem JSON with the right status`() = api {
        val milk = createMilk()
        // duplicate SKU → 409
        assertEquals(HttpStatusCode.Conflict,
            send("POST", "/api/catalog/products", admin, """{"sku":"MILK-1L","name":"Again","category":"dairy"}""").status)
        // unknown product / no price in this store → 404
        assertEquals(HttpStatusCode.NotFound, send("GET", "/api/catalog/products/${UUID.randomUUID()}", admin).status)
        assertEquals(HttpStatusCode.NotFound, send("GET", "/api/catalog/stores/$store/products/$milk/price", admin).status)
        // not a UUID, broken JSON, both discounts → 400
        assertEquals(HttpStatusCode.BadRequest, send("GET", "/api/catalog/products/abc", admin).status)
        assertEquals(HttpStatusCode.BadRequest, send("PUT", "/api/catalog/stores/$store/products/$milk/price", admin, """{"basePriceCents":""").status)
        assertEquals(HttpStatusCode.BadRequest, send("POST", "/api/catalog/campaigns", admin,
            """{"name":"x","productId":"$milk","percentOff":10,"fixedPriceCents":100,"startsAt":"2026-12-06T00:00:00Z","endsAt":"2026-12-07T00:00:00Z"}""").status)
        // business rules → 422: zero price, 95 % off, ends before it starts
        val zero = send("PUT", "/api/catalog/stores/$store/products/$milk/price", admin, """{"basePriceCents":0}""")
        assertEquals(HttpStatusCode.UnprocessableEntity, zero.status)
        assertEquals("application/problem+json", zero.headers["Content-Type"]?.substringBefore(";"))
        assertEquals(HttpStatusCode.UnprocessableEntity, send("POST", "/api/catalog/campaigns", admin,
            """{"name":"x","productId":"$milk","percentOff":95,"startsAt":"2026-12-06T00:00:00Z","endsAt":"2026-12-07T00:00:00Z"}""").status)
        assertEquals(HttpStatusCode.UnprocessableEntity, send("POST", "/api/catalog/campaigns", admin,
            """{"name":"x","productId":"$milk","percentOff":10,"startsAt":"2026-12-07T00:00:00Z","endsAt":"2026-12-06T00:00:00Z"}""").status)
    }

    @Test
    fun `metrics are public and show request timings by route template`() = testApplication {
        val registry = io.micrometer.prometheusmetrics.PrometheusMeterRegistry(io.micrometer.prometheusmetrics.PrometheusConfig.DEFAULT)
        application { catalogApi(service, { verifier(TestTokens.verifier) }, registry) }
        send("GET", "/api/catalog/products/${UUID.randomUUID()}", customer)
        val scrape = send("GET", "/metrics", token = null)
        assertEquals(HttpStatusCode.OK, scrape.status)
        assertTrue(scrape.bodyAsText().contains("/api/catalog/products/{productId}"), "route template, not the id")
    }
}
