package com.quickdrop.replenishment.domain

/**
 * Business rule broken. The REST adapter maps it to 422/409; nothing here knows about HTTP.
 * A sealed class: the compiler knows every case, so a `when` over it must handle them all.
 */
sealed class ReplenishmentException(message: String) : RuntimeException(message) {
    class InvalidPolicy(message: String) : ReplenishmentException(message)
    class InvalidQuantity(message: String) : ReplenishmentException(message)
    class InvalidTransition(val from: PurchaseOrderStatus, val to: PurchaseOrderStatus) :
        ReplenishmentException("purchase order cannot go from $from to $to")
}
