package com.quickdrop.order.domain

import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RestaurantOrderTest {
    private val t0 = Instant.parse("2026-12-07T10:00:00Z")
    private val venue = VenueSnapshot(UUID.randomUUID(), "Kuja Burger", GeoPoint(60.2941, 25.0412), open = true, prepMinutes = 15)
    private val burgerId = UUID.randomUUID()
    private val basket = Checkout.price(
        venue, listOf(MenuOffer(burgerId, "Cheeseburger", Cents(1290), true)),
        listOf(Wanted(burgerId, 1)), DeliveryAddress("Tikkurilantie 1", GeoPoint(60.2950, 25.0420)),
    )
    private fun placed() = RestaurantOrder.place(UUID.randomUUID(), "aino", basket, t0)

    @Test
    fun `the happy path`() {
        val accepted = placed().accept(t0.plusSeconds(60))
        assertEquals(Instant.parse("2026-12-07T10:16:00Z"), accepted.readyBy, "accepted + 15 min preparation")

        val ready = accepted.courierAssigned("c1", 240, t0.plusSeconds(70)).markReady(t0.plusSeconds(600))
        val atDoor = ready.courierArrived("c1", t0.plusSeconds(700))
        val pickedUp = atDoor.handOver(t0.plusSeconds(710))
        assertEquals(OrderStatus.PICKED_UP, pickedUp.status)
        assertEquals(OrderStatus.DELIVERED, pickedUp.delivered(t0.plusSeconds(1200)).status)
    }

    @Test
    fun `the bag is handed over only when ready and only to a courier at the door`() {
        val accepted = placed().accept(t0)
        assertFailsWith<OrderException.InvalidTransition> { accepted.courierArrived("c1", t0).handOver(t0) }
        val ready = accepted.markReady(t0)
        assertFailsWith<OrderException.CourierNotAtDoor> { ready.handOver(t0) }
        assertFailsWith<OrderException.CourierNotAtDoor> { ready.courierAssigned("c1", 60, t0).handOver(t0) }
    }

    @Test
    fun `the customer cancels only before the kitchen starts, the kitchen until pickup`() {
        val cancelled = placed().cancelByCustomer("changed my mind", t0)
        assertEquals(CancelledBy.CUSTOMER, cancelled.cancelledBy)
        assertFailsWith<OrderException.InvalidTransition> { placed().accept(t0).cancelByCustomer("too slow", t0) }

        val rejected = placed().accept(t0).markReady(t0).cancelByRestaurant("burnt", t0)
        assertEquals("burnt", rejected.cancelReason)
        val pickedUp = placed().accept(t0).markReady(t0).courierArrived("c1", t0).handOver(t0)
        assertFailsWith<OrderException.InvalidTransition> { pickedUp.cancelByRestaurant("oops", t0) }
        assertFailsWith<OrderException.MissingReason> { placed().cancelByCustomer(" ", t0) }
    }

    @Test
    fun `finished orders cannot move and late courier news is ignored`() {
        val cancelled = placed().cancelByCustomer("no", t0)
        assertFailsWith<OrderException.InvalidTransition> { cancelled.accept(t0) }
        assertEquals(cancelled, cancelled.courierAssigned("c1", 60, t0), "a courier for a cancelled order changes nothing")
        assertFailsWith<OrderException.InvalidTransition> { placed().markReady(t0) }
    }
}
