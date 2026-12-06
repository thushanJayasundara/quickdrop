package com.quickdrop.replenishment.adapter.`in`.web

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.quickdrop.replenishment.application.FakeStockLevels
import com.quickdrop.replenishment.application.InMemoryRepository
import com.quickdrop.replenishment.application.ReplenishmentService
import com.quickdrop.replenishment.application.SaleRecorded
import com.quickdrop.replenishment.application.StockLevel
import com.quickdrop.replenishment.domain.ReorderPolicy
import io.ktor.client.request.bearerAuth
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Date
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApiTest {
    private val issuer = "http://localhost:8081/realms/quickdrop"
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val algorithm = Algorithm.RSA256(keys.public as RSAPublicKey, keys.private as RSAPrivateKey)

    private val now = Instant.parse("2026-12-06T10:00:00Z")
    private val store = UUID.randomUUID()
    private val milk = UUID.randomUUID()
    private val repo = InMemoryRepository()
    private val stock = FakeStockLevels()
    private val service = ReplenishmentService(repo, repo, repo, stock, Clock.fixed(now, ZoneOffset.UTC))

    /** A Keycloak-shaped token signed with the test key. */
    private fun token(vararg roles: String, subject: String = "kc-admin-1", iss: String = issuer): String =
        JWT.create().withIssuer(iss).withSubject(subject)
            .withClaim("realm_access", mapOf("roles" to roles.toList()))
            .withExpiresAt(Date.from(Instant.now().plusSeconds(300)))
            .sign(algorithm)

    private val admin get() = token("ADMIN")
    private val picker get() = token("PICKER")
    private val customer get() = token("CUSTOMER")

    private fun api(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            replenishmentApi(service) { verifier(JWT.require(algorithm).withIssuer(issuer).build()) }
        }
        block()
    }

    private fun suggestMilk(): UUID {
        service.setPolicy(store, milk, ReorderPolicy(leadTimeDays = 2, packSize = 12))
        for (back in 0L until 28L) service.recordSale(SaleRecorded(UUID.randomUUID(), store, milk, 10, now.minusSeconds(back * 86_400)))
        stock.levels[store to milk] = StockLevel(onHand = 16, reserved = 2)
        return service.check(store, milk)!!.id
    }

    private suspend fun HttpResponse.json() = Json.parseToJsonElement(bodyAsText())

    @Test
    fun `health is public, everything else needs a valid token`() = api {
        assertEquals(HttpStatusCode.OK, client.get("/healthz").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/replenishment/stores/$store/purchase-orders").status)
        val forged = client.get("/api/replenishment/stores/$store/purchase-orders") { bearerAuth(token("ADMIN", iss = "http://evil")) }
        assertEquals(HttpStatusCode.Unauthorized, forged.status)
        assertTrue(forged.headers["Content-Type"]!!.startsWith("application/problem+json"))
    }

    @Test
    fun `roles decide who may read and who may change`() = api {
        val id = suggestMilk()
        assertEquals(HttpStatusCode.OK, client.get("/api/replenishment/purchase-orders/$id") { bearerAuth(picker) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/replenishment/purchase-orders/$id") { bearerAuth(customer) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/api/replenishment/purchase-orders/$id/approve") { bearerAuth(picker) }.status)
    }

    @Test
    fun `buyer lists suggestions and approves one with a new quantity`() = api {
        val id = suggestMilk()
        val list = client.get("/api/replenishment/stores/$store/purchase-orders?status=suggested") { bearerAuth(admin) }.json()
        assertEquals(id.toString(), list.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content)

        val approved = client.post("/api/replenishment/purchase-orders/$id/approve") {
            bearerAuth(admin); contentType(ContentType.Application.Json); setBody("""{"quantity":36}""")
        }
        assertEquals(HttpStatusCode.OK, approved.status)
        val body = approved.json().jsonObject
        assertEquals("ORDERED", body["status"]!!.jsonPrimitive.content)
        assertEquals("36", body["quantity"]!!.jsonPrimitive.content)
        assertEquals("kc-admin-1", body["decidedBy"]!!.jsonPrimitive.content) // from the token, not the body

        // approving twice is a state error
        assertEquals(HttpStatusCode.Conflict, client.post("/api/replenishment/purchase-orders/$id/approve") { bearerAuth(admin) }.status)
    }

    @Test
    fun `policies can be read and changed, invalid ones are refused`() = api {
        val path = "/api/replenishment/stores/$store/products/$milk/policy"
        assertEquals(HttpStatusCode.NotFound, client.get(path) { bearerAuth(admin) }.status)

        val put = client.put(path) {
            bearerAuth(admin); contentType(ContentType.Application.Json); setBody("""{"leadTimeDays":3,"packSize":6}""")
        }
        assertEquals(HttpStatusCode.OK, put.status)
        assertEquals("6", client.get(path) { bearerAuth(picker) }.json().jsonObject["packSize"]!!.jsonPrimitive.content)

        val invalid = client.put(path) {
            bearerAuth(admin); contentType(ContentType.Application.Json); setBody("""{"leadTimeDays":-1}""")
        }
        assertEquals(HttpStatusCode.UnprocessableEntity, invalid.status)
        val broken = client.put(path) {
            bearerAuth(admin); contentType(ContentType.Application.Json); setBody("""{"packSize":6}""") // leadTimeDays missing
        }
        assertEquals(HttpStatusCode.BadRequest, broken.status)
    }

    @Test
    fun `check on demand creates a suggestion once`() = api {
        service.setPolicy(store, milk, ReorderPolicy(leadTimeDays = 2, packSize = 12))
        for (back in 0L until 28L) service.recordSale(SaleRecorded(UUID.randomUUID(), store, milk, 10, now.minusSeconds(back * 86_400)))
        stock.levels[store to milk] = StockLevel(onHand = 16, reserved = 2)

        val path = "/api/replenishment/stores/$store/products/$milk/check"
        assertEquals(HttpStatusCode.Created, client.post(path) { bearerAuth(admin) }.status)
        assertEquals(HttpStatusCode.NoContent, client.post(path) { bearerAuth(admin) }.status)
    }

    @Test
    fun `bad ids and unknown orders`() = api {
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/replenishment/purchase-orders/not-a-uuid") { bearerAuth(admin) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/replenishment/purchase-orders/${UUID.randomUUID()}") { bearerAuth(admin) }.status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/replenishment/stores/$store/purchase-orders?status=nope") { bearerAuth(admin) }.status)
    }
}
