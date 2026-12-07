package com.quickdrop.order.adapter.`in`.kafka

import com.quickdrop.order.application.Actor
import com.quickdrop.order.application.Basket
import com.quickdrop.order.application.FakeVenues
import com.quickdrop.order.application.InMemoryOrders
import com.quickdrop.order.application.MutableClock
import com.quickdrop.order.application.RestaurantOrderService
import com.quickdrop.order.domain.Cents
import com.quickdrop.order.domain.CourierStatus
import com.quickdrop.order.domain.DeliveryAddress
import com.quickdrop.order.domain.GeoPoint
import com.quickdrop.order.domain.MenuOffer
import com.quickdrop.order.domain.VenueSnapshot
import com.quickdrop.order.domain.Wanted
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** courier.dispatch messages as JSON strings, the shape courier-service's outbox relay sends. */
class CourierEventHandlerTest {
    private val orders = InMemoryOrders()
    private val venues = FakeVenues()
    private val service = RestaurantOrderService(orders, venues, MutableClock(Instant.parse("2026-12-07T10:00:00Z")))
    private val handler = CourierEventHandler(service)
    private val kuja = VenueSnapshot(UUID.randomUUID(), "Kuja Burger", GeoPoint(60.2941, 25.0412), open = true, prepMinutes = 15)
    private val burger = MenuOffer(UUID.randomUUID(), "Cheeseburger", Cents(1290), true)
    private val aino = Actor("aino", setOf("CUSTOMER"), "t")
    private val veeti = Actor("veeti", setOf("VENUE"), "veeti-token")

    init {
        venues.venues[kuja.id] = kuja; venues.menus[kuja.id] = listOf(burger); venues.staff["veeti-token"] = setOf(kuja.id)
    }

    private fun acceptedOrder(): UUID {
        val o = service.place(aino, null, Basket(kuja.id, listOf(Wanted(burger.itemId, 1)), DeliveryAddress("Tikkurilantie 1", GeoPoint(60.2950, 25.0420))))
        service.accept(veeti, o.id)
        return o.id
    }

    private fun message(type: String, orderId: UUID, orderType: String = "RESTAURANT", eventId: UUID = UUID.randomUUID()) = """
        {"eventId":"$eventId","eventType":"$type","occurredAt":"2026-12-07T10:01:00Z","aggregateId":"$orderId","version":1,
         "payload":{"assignmentId":"${UUID.randomUUID()}","orderId":"$orderId","orderType":"$orderType",
                    "pickupId":"${kuja.id}","status":"ASSIGNED","courierId":"c0ffee00-0000-4000-8000-000000000001",
                    "distanceMeters":420,"etaSeconds":180}}
    """.trimIndent()

    @Test
    fun `courier assigned and at the door reach the order`() {
        val id = acceptedOrder()
        assertEquals(CourierEventHandler.Outcome.APPLIED, handler.handle(message("CourierAssigned", id)))
        assertEquals(180, orders.find(id)!!.courier?.etaSeconds)
        assertEquals(CourierEventHandler.Outcome.APPLIED, handler.handle(message("CourierArrived", id)))
        assertEquals(CourierStatus.AT_PICKUP, orders.find(id)!!.courier?.status)
    }

    @Test
    fun `grocery deliveries and other event types are not ours`() {
        val id = acceptedOrder()
        assertEquals(CourierEventHandler.Outcome.IGNORED, handler.handle(message("CourierAssigned", id, orderType = "GROCERY")))
        assertEquals(CourierEventHandler.Outcome.IGNORED, handler.handle(message("CourierLocationUpdated", id)))
        assertEquals(null, orders.find(id)!!.courier)
    }

    @Test
    fun `a redelivery is a duplicate`() {
        val id = acceptedOrder()
        val eventId = UUID.randomUUID()
        handler.handle(message("CourierAssigned", id, eventId = eventId))
        assertEquals(CourierEventHandler.Outcome.DUPLICATE, handler.handle(message("CourierAssigned", id, eventId = eventId)))
    }

    @Test
    fun `broken messages are poison and go to the DLQ`() {
        assertFailsWith<PoisonMessageException> { handler.handle("not json") }
        assertFailsWith<PoisonMessageException> { handler.handle("""{"eventId":"x","eventType":"CourierAssigned","payload":{"orderType":"RESTAURANT","orderId":"${UUID.randomUUID()}"}}""") }
        assertFailsWith<PoisonMessageException> { handler.handle("""{"eventId":"${UUID.randomUUID()}","eventType":"CourierArrived"}""") }
    }
}
