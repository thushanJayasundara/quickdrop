package com.quickdrop.venue.adapter.`in`.web

import com.quickdrop.venue.adapter.`in`.auth.TestTokens
import com.quickdrop.venue.application.InMemoryVenues
import com.quickdrop.venue.application.VenueService
import com.quickdrop.venue.domain.Cents
import com.quickdrop.venue.domain.GeoPoint
import com.quickdrop.venue.domain.MenuItem
import com.quickdrop.venue.domain.StaffEmail
import com.quickdrop.venue.domain.Venue
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.patch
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

/** The real Ktor app in memory, with tokens signed by a test key. */
class ApiTest {
    private val repo = InMemoryVenues()
    private val service = VenueService(repo, repo, repo)
    private val kuja = Venue(UUID.randomUUID(), "Kuja Burger", "burgers", "Tikkurilantie 10", GeoPoint(60.29, 25.04), open = true, prepMinutes = 15)
    private val curry = Venue(UUID.randomUUID(), "Curry Corner", "indian", "Kielotie 20", GeoPoint(60.28, 25.03), open = false, prepMinutes = 25)
    private val burger = MenuItem(UUID.randomUUID(), kuja.id, "Cheeseburger", "", "burgers", Cents(1290), available = true)

    private val veeti = TestTokens.token("VENUE", subject = "veeti", email = "venue@quickdrop.dev")
    private val customer = TestTokens.token("CUSTOMER", subject = "aino", email = "customer@quickdrop.dev")
    private val admin = TestTokens.token("ADMIN", subject = "anna", email = "admin@quickdrop.dev")

    init {
        repo.insert(kuja); repo.insert(curry); repo.insert(burger)
        repo.invite(kuja.id, StaffEmail.of("venue@quickdrop.dev"))
    }

    private fun api(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { venueApi(service, { verifier(TestTokens.verifier) }) }
        block()
    }

    private suspend fun ApplicationTestBuilder.send(method: String, path: String, token: String?, body: String? = null): HttpResponse {
        val setup: HttpRequestBuilder.() -> Unit = {
            if (token != null) bearerAuth(token)
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }
        return when (method) {
            "GET" -> client.get(path, setup)
            "POST" -> client.post(path, setup)
            "PUT" -> client.put(path, setup)
            "PATCH" -> client.patch(path, setup)
            else -> error(method)
        }
    }

    @Test
    fun `a customer lists restaurants and reads a menu`() = api {
        val list = send("GET", "/api/venues", customer)
        assertEquals(HttpStatusCode.OK, list.status)
        val names = Json.parseToJsonElement(list.bodyAsText()).jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals(listOf("Kuja Burger", "Curry Corner"), names, "open first")

        val menu = Json.parseToJsonElement(send("GET", "/api/venues/${kuja.id}", customer).bodyAsText()).jsonObject
        assertEquals("1290", (menu["items"] as JsonArray)[0].jsonObject["priceCents"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the kitchen claims its restaurant, then manages only that one`() = api {
        val mine = send("GET", "/api/venues/mine", veeti)
        assertEquals(HttpStatusCode.OK, mine.status)
        assertEquals(kuja.id.toString(), Json.parseToJsonElement(mine.bodyAsText()).jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content)

        assertEquals(HttpStatusCode.OK, send("PATCH", "/api/venues/${kuja.id}/menu/${burger.id}", veeti, """{"available":false}""").status)
        assertEquals(HttpStatusCode.OK, send("PUT", "/api/venues/${kuja.id}/open", veeti, """{"open":false}""").status)
        assertEquals(HttpStatusCode.Forbidden, send("PUT", "/api/venues/${curry.id}/open", veeti, """{"open":true}""").status)
    }

    @Test
    fun `roles and inputs are checked`() = api {
        assertEquals(HttpStatusCode.Unauthorized, send("GET", "/api/venues", null).status)
        assertEquals(HttpStatusCode.Forbidden, send("GET", "/api/venues/mine", customer).status)
        assertEquals(HttpStatusCode.Forbidden, send("POST", "/api/venues", veeti, """{"name":"X","cuisine":"x","address":"x","lat":60,"lng":25,"prepMinutes":10}""").status)
        assertEquals(HttpStatusCode.BadRequest, send("GET", "/api/venues/not-a-uuid", customer).status)
        assertEquals(HttpStatusCode.NotFound, send("GET", "/api/venues/${UUID.randomUUID()}", customer).status)
        // a dish for 0 € breaks a business rule: 422
        assertEquals(HttpStatusCode.UnprocessableEntity,
            send("POST", "/api/venues/${kuja.id}/menu", admin, """{"name":"Free","category":"x","priceCents":0}""").status)
    }

    @Test
    fun `ADMIN adds a restaurant, which starts closed`() = api {
        val r = send("POST", "/api/venues", admin, """{"name":"Pizzeria Sole","cuisine":"pizza","address":"Ratatie 11","lat":60.2958,"lng":25.0489,"prepMinutes":18}""")
        assertEquals(HttpStatusCode.Created, r.status)
        assertEquals("false", Json.parseToJsonElement(r.bodyAsText()).jsonObject["open"]!!.jsonPrimitive.content)
    }
}
