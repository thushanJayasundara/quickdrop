package com.quickdrop.order.application

import com.quickdrop.order.domain.Cents
import com.quickdrop.order.domain.CourierStatus
import com.quickdrop.order.domain.DeliveryAddress
import com.quickdrop.order.domain.GeoPoint
import com.quickdrop.order.domain.MenuOffer
import com.quickdrop.order.domain.OrderException
import com.quickdrop.order.domain.OrderStatus
import com.quickdrop.order.domain.VenueSnapshot
import com.quickdrop.order.domain.Wanted
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RestaurantOrderServiceTest {
    private val orders = InMemoryOrders()
    private val venues = FakeVenues()
    private val clock = MutableClock(Instant.parse("2026-12-07T10:00:00Z"))
    private val service = RestaurantOrderService(orders, venues, clock)

    private val kuja = VenueSnapshot(UUID.randomUUID(), "Kuja Burger", GeoPoint(60.2941, 25.0412), open = true, prepMinutes = 15)
    private val curry = VenueSnapshot(UUID.randomUUID(), "Curry Corner", GeoPoint(60.2895, 25.0391), open = true, prepMinutes = 25)
    private val burger = MenuOffer(UUID.randomUUID(), "Cheeseburger", Cents(1290), true)
    private val home = DeliveryAddress("Tikkurilantie 1", GeoPoint(60.2950, 25.0420))

    private val aino = Actor("aino", setOf("CUSTOMER"), "aino-token")
    private val bob = Actor("bob", setOf("CUSTOMER"), "bob-token")
    private val veeti = Actor("veeti", setOf("VENUE"), "veeti-token")       // works at Kuja Burger
    private val other = Actor("other", setOf("VENUE"), "other-token")       // works at Curry Corner
    private val admin = Actor("anna", setOf("ADMIN"), "anna-token")

    init {
        venues.venues[kuja.id] = kuja; venues.venues[curry.id] = curry
        venues.menus[kuja.id] = listOf(burger)
        venues.staff["veeti-token"] = setOf(kuja.id); venues.staff["other-token"] = setOf(curry.id)
    }

    private fun basket(qty: Int = 2) = Basket(kuja.id, listOf(Wanted(burger.itemId, qty)), home)
    private fun place(id: UUID = UUID.randomUUID()) = service.place(aino, id, basket())

    @Test
    fun `placing an order saves it with an OrderPlaced event and the prices from venue-service`() {
        val order = place()

        assertEquals(OrderStatus.PLACED, order.status)
        assertEquals(Cents(2 * 1290 + 190), order.total)
        assertEquals(listOf("OrderPlaced"), orders.events.map { it.eventType })
        val payload = Json.parseToJsonElement(orders.events[0].payload).jsonObject
        assertEquals("2770", payload["totalCents"]!!.jsonPrimitive.content)
        assertEquals(order.id.toString(), orders.events[0].aggregateId, "the Kafka key is the order id")
    }

    @Test
    fun `tapping Place order twice gives the same order, not two`() {
        val id = UUID.randomUUID()
        val first = place(id)
        val again = place(id)
        assertEquals(first, again)
        assertEquals(1, orders.orders.size)
        // somebody else using that id is refused
        assertFailsWith<OrderExistsException> { service.place(bob, id, basket()) }
    }

    @Test
    fun `only customers order, and only what the restaurant sells right now`() {
        assertFailsWith<NotAllowedException> { service.place(veeti, null, basket()) }
        venues.menus[kuja.id] = listOf(burger.copy(available = false))
        assertFailsWith<OrderException.SoldOut> { place() }
        assertFailsWith<UnknownVenueException> { service.place(aino, null, basket().copy(venueId = UUID.randomUUID())) }
        venues.down = true
        assertFailsWith<VenueUnavailableException> { place() }
        assertEquals(0, orders.orders.size)
    }

    @Test
    fun `the price preview and the order agree, and the preview saves nothing`() {
        val preview = service.quote(aino, basket(3))
        val order = service.place(aino, null, basket(3))
        assertEquals(preview.total, order.total)
        assertEquals(1, orders.orders.size)
    }

    @Test
    fun `the kitchen of the restaurant moves the order, other kitchens and customers cannot`() {
        val order = place()

        assertFailsWith<OrderNotFoundException> { service.accept(other, order.id) }
        assertFailsWith<OrderNotFoundException> { service.accept(bob, order.id) }
        val accepted = service.accept(veeti, order.id)
        assertEquals(OrderStatus.ACCEPTED, accepted.status)
        assertEquals(1, accepted.version)

        val event = orders.events.last()
        assertEquals("OrderAccepted", event.eventType)
        val pickup = Json.parseToJsonElement(event.payload).jsonObject["pickup"]!!.jsonObject
        assertEquals("Kuja Burger", pickup["name"]!!.jsonPrimitive.content, "courier-service dispatches from this")
        assertEquals(listOf(OrderStatus.PLACED, OrderStatus.ACCEPTED), orders.history.map { it.second })
        assertEquals("veeti", orders.history.last().third, "the status history records who")
    }

    @Test
    fun `hand-over needs the courier at the door`() {
        val order = place()
        service.accept(veeti, order.id)
        service.markReady(veeti, order.id)
        assertFailsWith<OrderException.CourierNotAtDoor> { service.handOver(veeti, order.id) }

        service.onCourierUpdate(CourierUpdate(UUID.randomUUID(), CourierUpdate.Type.ARRIVED, order.id, "courier-1", null))
        assertEquals(CourierStatus.AT_PICKUP, orders.find(order.id)!!.courier?.status)
        assertEquals(OrderStatus.PICKED_UP, service.handOver(veeti, order.id).status)
        assertEquals("OrderPickedUp", orders.events.last().eventType)
    }

    @Test
    fun `who sees an order`() {
        val order = place()
        assertEquals(order.id, service.order(aino, order.id).id)
        assertEquals(order.id, service.order(veeti, order.id).id)
        assertEquals(order.id, service.order(admin, order.id).id)
        assertFailsWith<OrderNotFoundException> { service.order(bob, order.id) }
        assertFailsWith<OrderNotFoundException> { service.order(other, order.id) }
    }

    @Test
    fun `the kitchen screen lists its own restaurant's open orders, oldest first`() {
        val first = place()
        clock.now = clock.now.plusSeconds(60)
        val second = place()
        service.reject(veeti, second.id, "out of buns")

        assertEquals(listOf(first.id), service.kitchen(veeti, kuja.id).map { it.id })
        assertFailsWith<NotAllowedException> { service.kitchen(other, kuja.id) }
        assertFailsWith<NotAllowedException> { service.kitchen(aino, kuja.id) }
        assertEquals(2, service.myOrders(aino).size)
    }

    @Test
    fun `a customer cancels while placed, an admin any time before pickup`() {
        val mine = place()
        assertFailsWith<OrderNotFoundException> { service.cancel(bob, mine.id, "not mine") }
        assertEquals(OrderStatus.CANCELLED, service.cancel(aino, mine.id, "changed my mind").status)

        val started = place()
        service.accept(veeti, started.id)
        assertFailsWith<OrderException.InvalidTransition> { service.cancel(aino, started.id, "too late") }
        assertEquals(OrderStatus.CANCELLED, service.cancel(admin, started.id, "customer called support").status)
    }

    @Test
    fun `two kitchen tablets accept at once and the second must reload`() {
        val order = place()
        val stale = orders.find(order.id)!!
        service.accept(veeti, order.id)
        assertFailsWith<ConcurrentChangeException> { orders.update(stale.accept(clock.instant()), emptyList(), "veeti") }
    }

    private fun courier(type: CourierUpdate.Type, orderId: UUID, courierId: String? = "courier-1", eta: Int? = null, eventId: UUID = UUID.randomUUID()) =
        service.onCourierUpdate(CourierUpdate(eventId, type, orderId, courierId, eta))

    @Test
    fun `courier news moves the order from the kitchen to the customer's door`() {
        val order = place()
        service.accept(veeti, order.id)

        assertEquals(CourierOutcome.APPLIED, courier(CourierUpdate.Type.ASSIGNED, order.id, eta = 240))
        assertEquals(240, orders.find(order.id)!!.courier?.etaSeconds)
        service.markReady(veeti, order.id)
        assertEquals(CourierOutcome.APPLIED, courier(CourierUpdate.Type.ARRIVED, order.id))
        service.handOver(veeti, order.id)
        assertEquals(CourierOutcome.APPLIED, courier(CourierUpdate.Type.DELIVERED, order.id))

        assertEquals(OrderStatus.DELIVERED, orders.find(order.id)!!.status)
        assertEquals("OrderDelivered", orders.events.last().eventType)
        assertEquals("courier-service", orders.history.last().third)
    }

    @Test
    fun `a redelivered courier event is applied once, stale news changes nothing`() {
        val order = place()
        service.accept(veeti, order.id)
        val eventId = UUID.randomUUID()

        assertEquals(CourierOutcome.APPLIED, courier(CourierUpdate.Type.ASSIGNED, order.id, eventId = eventId))
        assertEquals(CourierOutcome.DUPLICATE, courier(CourierUpdate.Type.ASSIGNED, order.id, eventId = eventId))
        assertEquals(CourierOutcome.NO_CHANGE, courier(CourierUpdate.Type.DELIVERED, order.id), "not picked up: stale")
        assertEquals(CourierOutcome.UNKNOWN_ORDER, courier(CourierUpdate.Type.ASSIGNED, UUID.randomUUID()))

        assertEquals(CourierOutcome.APPLIED, courier(CourierUpdate.Type.DISPATCH_CANCELLED, order.id))
        assertEquals(null, orders.find(order.id)!!.courier, "the kitchen waits for a new courier")
    }
}
