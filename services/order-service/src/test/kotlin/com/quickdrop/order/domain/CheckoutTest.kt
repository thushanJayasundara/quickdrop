package com.quickdrop.order.domain

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CheckoutTest {
    private val kuja = VenueSnapshot(UUID.randomUUID(), "Kuja Burger", GeoPoint(60.2941, 25.0412), open = true, prepMinutes = 15)
    private val burger = MenuOffer(UUID.randomUUID(), "Cheeseburger", Cents(1290), available = true)
    private val fries = MenuOffer(UUID.randomUUID(), "Fries", Cents(450), available = true)
    private val tea = MenuOffer(UUID.randomUUID(), "Jasmine tea", Cents(350), available = false)
    private val near = DeliveryAddress("Tikkurilantie 1", GeoPoint(60.2950, 25.0420))
    private val offers = listOf(burger, fries, tea)

    @Test
    fun `lines get the restaurant's current price and the total adds the fee`() {
        val basket = Checkout.price(kuja, offers, listOf(Wanted(burger.itemId, 2), Wanted(fries.itemId, 1)), near)

        assertEquals(listOf("Cheeseburger" to Cents(1290), "Fries" to Cents(450)), basket.lines.map { it.name to it.unitPrice })
        assertEquals(Cents(2 * 1290 + 450), basket.subtotal)
        assertEquals(Cents(190), basket.deliveryFee, "about 100 m away")
        assertEquals(Cents(2 * 1290 + 450 + 190), basket.total)
    }

    @Test
    fun `a closed restaurant, a sold-out dish or a dish from another menu is refused`() {
        assertFailsWith<OrderException.RestaurantClosed> { Checkout.price(kuja.copy(open = false), offers, listOf(Wanted(burger.itemId, 1)), near) }
        val soldOut = assertFailsWith<OrderException.SoldOut> { Checkout.price(kuja, offers, listOf(Wanted(tea.itemId, 1)), near) }
        assertEquals("sold out: Jasmine tea", soldOut.message)
        assertFailsWith<OrderException.NotOnMenu> { Checkout.price(kuja, offers, listOf(Wanted(UUID.randomUUID(), 1)), near) }
    }

    @Test
    fun `the basket itself must make sense`() {
        fun price(vararg w: Wanted) = Checkout.price(kuja, offers, w.toList(), near)
        assertFailsWith<OrderException.InvalidOrder> { price() }
        assertFailsWith<OrderException.InvalidOrder> { price(Wanted(burger.itemId, 0)) }
        assertFailsWith<OrderException.InvalidOrder> { price(Wanted(burger.itemId, 21)) }
        assertFailsWith<OrderException.InvalidOrder> { price(Wanted(burger.itemId, 1), Wanted(burger.itemId, 1)) }
        assertFailsWith<OrderException.InvalidOrder> { price(Wanted(burger.itemId, 20), Wanted(fries.itemId, 20), Wanted(tea.itemId, 11)) }
    }

    @Test
    fun `an address too far away is refused`() {
        val helsinki = DeliveryAddress("Mannerheimintie 1", GeoPoint(60.1699, 24.9384))
        assertFailsWith<OrderException.OutOfRange> { Checkout.price(kuja, offers, listOf(Wanted(burger.itemId, 1)), helsinki) }
    }
}
