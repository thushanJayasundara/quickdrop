package com.quickdrop.catalog.adapter.`in`.kafka

import com.quickdrop.catalog.application.CatalogService
import com.quickdrop.catalog.application.InMemoryCatalog
import com.quickdrop.catalog.application.MutableClock
import com.quickdrop.catalog.domain.Cents
import com.quickdrop.catalog.domain.MarkdownRule
import java.time.Instant
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class InventoryEventHandlerTest {
    private val clock = MutableClock(Instant.parse("2026-12-06T10:00:00Z"))
    private val store = UUID.randomUUID()
    private lateinit var service: CatalogService
    private lateinit var handler: InventoryEventHandler
    private lateinit var milk: UUID

    @BeforeTest
    fun setUp() {
        val repo = InMemoryCatalog()
        service = CatalogService(repo, repo, repo, repo, repo, clock)
        handler = InventoryEventHandler(service)
        milk = service.createProduct("MILK-1L", "Milk 1 l", "dairy", 10).id
        service.setBasePrice(store, milk, Cents(249))
        service.setMarkdownRule(MarkdownRule("dairy", 2, 30))
    }

    /** Exactly what inventory-service's relay puts on inventory.stock. */
    private fun lotEvent(
        eventId: String = UUID.randomUUID().toString(),
        productId: String = milk.toString(),
        expiresOn: String = "2026-12-07",
        type: String = "LotNearExpiry",
    ) = """
        {"eventId":"$eventId","eventType":"$type","occurredAt":"2026-12-06T10:00:00Z",
         "aggregateId":"$store:$productId","version":1,
         "payload":{"storeId":"$store","productId":"$productId","lotId":"${UUID.randomUUID()}",
                    "quantity":6,"expiresOn":"$expiresOn","daysLeft":1,"addedLater":"ignored"}}
    """.trimIndent()

    @Test
    fun `LotNearExpiry marks the product down, the same event again is a duplicate`() {
        val event = lotEvent()
        assertEquals(InventoryEventHandler.Outcome.MARKDOWN_APPLIED, handler.handle(event))
        assertEquals(InventoryEventHandler.Outcome.DUPLICATE, handler.handle(event))
        assertEquals(Cents(174), service.price(store, milk).price)
    }

    @Test
    fun `a lot too far from its date, or of an unknown product, changes nothing`() {
        assertEquals(InventoryEventHandler.Outcome.NOT_APPLICABLE, handler.handle(lotEvent(expiresOn = "2026-12-20")))
        assertEquals(InventoryEventHandler.Outcome.NOT_APPLICABLE, handler.handle(lotEvent(productId = UUID.randomUUID().toString())))
        assertEquals(Cents(249), service.price(store, milk).price)
    }

    @Test
    fun `other stock events are ignored without even reading the payload`() {
        assertEquals(InventoryEventHandler.Outcome.IGNORED, handler.handle(lotEvent(type = "StockCommitted")))
        assertEquals(InventoryEventHandler.Outcome.IGNORED,
            handler.handle("""{"eventId":"x","eventType":"StockReserved","payload":{}}"""))
    }

    @Test
    fun `broken messages are poison - they go to the DLQ instead of being retried`() {
        assertFailsWith<PoisonMessageException> { handler.handle("this is not json") }
        assertFailsWith<PoisonMessageException> { handler.handle("[1, 2]") }
        assertFailsWith<PoisonMessageException> { handler.handle(lotEvent(eventId = "not-a-uuid")) }
        assertFailsWith<PoisonMessageException> { handler.handle(lotEvent(expiresOn = "7.12.2026")) }
        assertFailsWith<PoisonMessageException> {
            handler.handle("""{"eventId":"${UUID.randomUUID()}","eventType":"LotNearExpiry"}""")
        }
    }
}
