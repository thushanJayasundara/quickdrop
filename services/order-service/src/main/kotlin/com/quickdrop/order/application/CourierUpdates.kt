package com.quickdrop.order.application

import java.util.UUID

/** What courier-service told us about a restaurant order (from courier.dispatch). */
data class CourierUpdate(
    val eventId: UUID,
    val type: Type,
    val orderId: UUID,
    val courierId: String?,
    val etaSeconds: Int?,
) {
    enum class Type { ASSIGNED, ARRIVED, DELIVERED, DISPATCH_CANCELLED }
}

/** How a courier update ended (also the metric label). */
enum class CourierOutcome { APPLIED, NO_CHANGE, DUPLICATE, UNKNOWN_ORDER }
