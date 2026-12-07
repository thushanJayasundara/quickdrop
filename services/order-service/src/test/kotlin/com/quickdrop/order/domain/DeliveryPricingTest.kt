package com.quickdrop.order.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DeliveryPricingTest {
    @Test
    fun `the fee grows by 50 cents for every started 500 m after the first 1_5 km`() {
        assertEquals(Cents(190), DeliveryPricing.fee(0))
        assertEquals(Cents(190), DeliveryPricing.fee(1_500))
        assertEquals(Cents(240), DeliveryPricing.fee(1_501), "one metre over starts a new step")
        assertEquals(Cents(240), DeliveryPricing.fee(2_000))
        assertEquals(Cents(340), DeliveryPricing.fee(3_000))
        assertEquals(Cents(840), DeliveryPricing.fee(8_000))
    }

    @Test
    fun `we do not deliver further than 8 km`() {
        assertFailsWith<OrderException.OutOfRange> { DeliveryPricing.fee(8_001) }
    }

    @Test
    fun `distance between two points in Vantaa`() {
        val tikkurila = GeoPoint(60.2925, 25.0440)
        assertEquals(0, tikkurila.metersTo(tikkurila))
        // 0.01 degrees north is about 1.11 km anywhere
        assertEquals(1112, tikkurila.metersTo(GeoPoint(60.3025, 25.0440)), "within a metre")
        // Tikkurila to Helsinki railway station: 14.65 km as the crow flies
        val helsinki = GeoPoint(60.1710, 24.9414)
        assertEquals(14_650, tikkurila.metersTo(helsinki))
    }
}
