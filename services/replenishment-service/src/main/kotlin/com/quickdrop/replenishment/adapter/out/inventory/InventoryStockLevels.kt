package com.quickdrop.replenishment.adapter.out.inventory

import com.quickdrop.replenishment.application.StockLevel
import com.quickdrop.replenishment.application.StockLevels
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import io.grpc.Metadata
import io.grpc.StatusRuntimeException
import io.grpc.stub.MetadataUtils
import inventory.v1.Inventory
import inventory.v1.InventoryServiceGrpc
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Inventory did not answer in time or refused the call. The caller may try again later. */
class StockUnavailableException(message: String, cause: Throwable) : RuntimeException(message, cause)

/**
 * Outbound gRPC adapter: implements the StockLevels port by calling inventory's GetStockLevels.
 * Blocking stub on purpose: it is called from the Kafka consumer thread and from Dispatchers.IO.
 */
class InventoryStockLevels(
    private val channel: ManagedChannel,
    private val tokens: TokenSource?,          // null = no auth (tests, AUTH_ENABLED=false)
    private val deadline: Duration = Duration.ofSeconds(2),
) : StockLevels, AutoCloseable {

    companion object {
        private val AUTHORIZATION: Metadata.Key<String> = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)

        /** Plain text inside the cluster for now; mTLS between services is the production step. */
        fun connect(address: String, tokens: TokenSource?, deadline: Duration = Duration.ofSeconds(2)) =
            InventoryStockLevels(ManagedChannelBuilder.forTarget(address).usePlaintext().build(), tokens, deadline)
    }

    private val stub = InventoryServiceGrpc.newBlockingStub(channel)

    override fun level(storeId: UUID, productId: UUID): StockLevel? {
        val request = Inventory.GetStockLevelsRequest.newBuilder()
            .setStoreId(storeId.toString())
            .addProductIds(productId.toString())
            .build()
        val response = try {
            callStub().getStockLevels(request)
        } catch (e: StatusRuntimeException) {
            throw StockUnavailableException("inventory GetStockLevels failed: ${e.status.code}", e)
        }
        return response.levelsList
            .firstOrNull { it.productId == productId.toString() }
            ?.let { StockLevel(onHand = it.onHand, reserved = it.reserved) }
    }

    /** A fresh deadline and the current service token on every call. */
    private fun callStub(): InventoryServiceGrpc.InventoryServiceBlockingStub {
        var s = stub.withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS)
        tokens?.let {
            val headers = Metadata().apply { put(AUTHORIZATION, "Bearer ${it.token()}") }
            s = s.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
        }
        return s
    }

    override fun close() {
        channel.shutdown().awaitTermination(5, TimeUnit.SECONDS)
    }
}
