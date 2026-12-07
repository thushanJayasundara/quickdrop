package com.quickdrop.order.domain

/**
 * A business rule was broken. The REST adapter maps these to 409/422; nothing here knows HTTP.
 * Sealed: a `when` over it must handle every case.
 */
sealed class OrderException(message: String) : RuntimeException(message) {
    /** The basket itself is wrong: no lines, a quantity of 0, the same dish twice, too much. */
    class InvalidOrder(message: String) : OrderException(message)
    class RestaurantClosed(name: String) : OrderException("$name is closed right now")
    class NotOnMenu(ids: Collection<Any>) : OrderException("not on this restaurant's menu: ${ids.joinToString()}")
    class SoldOut(names: Collection<String>) : OrderException("sold out: ${names.joinToString()}")
    class OutOfRange(meters: Int) : OrderException("the address is ${meters / 1000.0} km away; we deliver up to ${DeliveryPricing.MAX_DISTANCE_METERS / 1000} km")
    /** The order is not in a state that allows this (accept a cancelled order, cancel a picked-up one). */
    class InvalidTransition(from: OrderStatus, action: String) : OrderException("cannot $action an order that is ${from.name.lowercase()}")
    class CourierNotAtDoor : OrderException("the bag can only be handed to a courier who is at the door")
    class MissingReason : OrderException("a reason is needed")
}
