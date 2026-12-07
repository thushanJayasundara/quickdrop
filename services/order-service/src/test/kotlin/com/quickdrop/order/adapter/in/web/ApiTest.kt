package com.quickdrop.order.adapter.`in`.web

import com.quickdrop.order.adapter.`in`.auth.TestTokens
import com.quickdrop.order.application.FakeVenues
import com.quickdrop.order.application.InMemoryOrders
import com.quickdrop.order.application.MutableClock
import com.quickdrop.order.application.RestaurantOrderService
import com.quickdrop.order.domain.Cents
import com.quickdrop.order.domain.GeoPoint
import com.quickdrop.order.domain.MenuOffer
import com.quickdrop.order.domain.VenueSnapshot
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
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

/** The real Ktor app in memory, with tokens signed by a test key and a fake venue-service. */
class ApiTest {
    private val orders = InMemoryOrders()
    private val venues = FakeVenues()
    private val service = RestaurantOrderService(orders, venues, MutableClock(Instant.parse("2026-12-07T10:00:00Z")))
    private val kuja = VenueSnapshot(UUID.randomUUID(), "Kuja Burger", GeoPoint(60.2941, 25.0412), open = true, prepMinutes = 15)
    private val burger = MenuOffer(UUID.randomUUID(), "Cheeseburger", Cents(1290), true)

    private val aino = TestTokens.token("CUSTOMER", subject = "aino")
    private val bob = TestTokens.token("CUSTOMER", subject = "bob")
    private val veeti = TestTokens.token("VENUE", subject = "veeti")

    init {
        venues.venues[kuja.id] = kuja
        venues.menus[kuja.id] = listOf(burger)
        venues.staff[veeti] = setOf(kuja.id) // FakeVenues keys staff by the token it is given
    }

    private fun api(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { orderApi(service, { verifier(TestTokens.verifier) }) }
        block()
    }

    private suspend fun ApplicationTestBuilder.send(method: String, path: String, token: String?, body: String? = null): HttpResponse {
        val setup: HttpRequestBuilder.() -> Unit = {
            if (token != null) bearerAuth(token)
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }
        return if (method == "GET") client.get(path, setup) else client.post(path, setup)
    }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private fun basket(orderId: String? = null, qty: Int = 2) =
        """{${orderId?.let { "\"orderId\":\"$it\"," } ?: ""}"venueId":"${kuja.id}","items":[{"menuItemId":"${burger.itemId}","quantity":$qty}],
            "delivery":{"address":"Tikkurilantie 1","lat":60.2950,"lng":25.0420}}"""

    @Test
    fun `a customer previews the price, orders, and the kitchen accepts`() = api {
        val quote = send("POST", "/api/restaurant-orders/quote", aino, basket()).json()
        assertEquals("2770", quote["totalCents"]!!.jsonPrimitive.content, "2 × 12.90 + 1.90 delivery")

        val id = UUID.randomUUID().toString()
        val placed = send("POST", "/api/restaurant-orders", aino, basket(id))
        assertEquals(HttpStatusCode.Created, placed.status)
        assertEquals("/api/restaurant-orders/$id", placed.headers["Location"])
        assertEquals(HttpStatusCode.Created, send("POST", "/api/restaurant-orders", aino, basket(id)).status, "a retried checkout gets the same order")
        assertEquals(1, orders.orders.size)

        val kitchen = Json.parseToJsonElement(send("GET", "/api/restaurant-orders/venues/${kuja.id}", veeti).bodyAsText()).jsonArray
        assertEquals(id, kitchen.single().jsonObject["id"]!!.jsonPrimitive.content)

        val accepted = send("POST", "/api/restaurant-orders/$id/accept", veeti).json()
        assertEquals("ACCEPTED", accepted["status"]!!.jsonPrimitive.content)
        assertEquals("2026-12-07T10:15:00Z", accepted["readyBy"]!!.jsonPrimitive.content)
    }

    @Test
    fun `status codes for the usual mistakes`() = api {
        assertEquals(HttpStatusCode.Unauthorized, send("GET", "/api/restaurant-orders/mine", null).status)
        assertEquals(HttpStatusCode.Forbidden, send("POST", "/api/restaurant-orders", veeti, basket()).status, "kitchens do not order")
        assertEquals(HttpStatusCode.BadRequest, send("POST", "/api/restaurant-orders", aino, basket(orderId = "nope")).status)
        assertEquals(HttpStatusCode.UnprocessableEntity, send("POST", "/api/restaurant-orders", aino, basket(qty = 0)).status)

        val id = send("POST", "/api/restaurant-orders", aino, basket()).json()["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.NotFound, send("GET", "/api/restaurant-orders/$id", bob).status, "someone else's order does not exist")
        assertEquals(HttpStatusCode.Conflict, send("POST", "/api/restaurant-orders/$id/ready", veeti).status, "not accepted yet")
        assertEquals(HttpStatusCode.Forbidden, send("GET", "/api/restaurant-orders/venues/${UUID.randomUUID()}", veeti).status)

        venues.down = true
        val down = send("POST", "/api/restaurant-orders/quote", aino, basket())
        assertEquals(HttpStatusCode.ServiceUnavailable, down.status)
        assertEquals("2", down.headers["Retry-After"])
    }

    @Test
    fun `a customer cancels a placed order and lists their orders`() = api {
        val id = send("POST", "/api/restaurant-orders", aino, basket()).json()["id"]!!.jsonPrimitive.content
        val cancelled = send("POST", "/api/restaurant-orders/$id/cancel", aino, """{"reason":"changed my mind"}""").json()
        assertEquals("CANCELLED", cancelled["status"]!!.jsonPrimitive.content)
        assertEquals("CUSTOMER", cancelled["cancelledBy"]!!.jsonPrimitive.content)
        assertEquals(1, Json.parseToJsonElement(send("GET", "/api/restaurant-orders/mine", aino).bodyAsText()).jsonArray.size)
    }
}
