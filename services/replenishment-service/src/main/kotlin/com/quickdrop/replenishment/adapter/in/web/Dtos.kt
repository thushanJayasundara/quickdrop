package com.quickdrop.replenishment.adapter.`in`.web

import com.quickdrop.replenishment.domain.PurchaseOrder
import com.quickdrop.replenishment.domain.ReorderPolicy
import kotlinx.serialization.Serializable

/* JSON shapes of the REST API. Kept apart from the domain, so the API can stay stable while the
   domain changes (and the domain never gets serialization annotations). */

@Serializable
data class PurchaseOrderDto(
    val id: String,
    val storeId: String,
    val productId: String,
    val quantity: Int,
    val status: String,
    val reason: String,
    val decidedBy: String? = null,
    val receivedQuantity: Int? = null,
    val version: Int,
    val createdAt: String,
    val updatedAt: String,
) {
    companion object {
        fun of(po: PurchaseOrder) = PurchaseOrderDto(
            po.id.toString(), po.storeId.toString(), po.productId.toString(), po.quantity, po.status.name,
            po.reason, po.decidedBy, po.receivedQuantity, po.version, po.createdAt.toString(), po.updatedAt.toString(),
        )
    }
}

@Serializable
data class PolicyDto(
    val leadTimeDays: Int,
    val reviewPeriodDays: Int = 1,
    val serviceLevelZ: Double = 1.65,
    val packSize: Int = 1,
    val minOrderPacks: Int = 1,
) {
    fun toDomain() = ReorderPolicy(leadTimeDays, reviewPeriodDays, serviceLevelZ, packSize, minOrderPacks)

    companion object {
        fun of(p: ReorderPolicy) = PolicyDto(p.leadTimeDays, p.reviewPeriodDays, p.serviceLevelZ, p.packSize, p.minOrderPacks)
    }
}

@Serializable
data class ApproveRequest(val quantity: Int? = null)

@Serializable
data class Problem(val title: String, val status: Int, val detail: String)
