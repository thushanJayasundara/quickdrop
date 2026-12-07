package com.quickdrop.replenishment.adapter.out.inventory

import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.Status
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.StreamObserver
import inventory.v1.Inventory
import inventory.v1.InventoryServiceGrpc
import java.time.Duration
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** A real gRPC server, in memory, plays inventory-service. */
class InventoryStockLevelsTest {
    private val store = UUID.randomUUID()
    private val milk = UUID.randomUUID()
    private val name = InProcessServerBuilder.generateName()
    @Volatile private var lastAuth: String? = null
    @Volatile private var delayMs = 0L
    @Volatile private var fail: Status? = null

    private val fake = object : InventoryServiceGrpc.InventoryServiceImplBase() {
        override fun getStockLevels(request: Inventory.GetStockLevelsRequest, observer: StreamObserver<Inventory.GetStockLevelsResponse>) {
            if (delayMs > 0) Thread.sleep(delayMs)
            fail?.let { observer.onError(it.asRuntimeException()); return }
            val levels = request.productIdsList.filter { it == milk.toString() }.map {
                Inventory.StockLevel.newBuilder().setProductId(it).setOnHand(16).setReserved(2).setAvailable(14).build()
            }
            observer.onNext(Inventory.GetStockLevelsResponse.newBuilder().addAllLevels(levels).build())
            observer.onCompleted()
        }
    }

    private val captureAuth = object : ServerInterceptor {
        override fun <Q, A> interceptCall(call: ServerCall<Q, A>, headers: Metadata, next: ServerCallHandler<Q, A>): ServerCall.Listener<Q> {
            lastAuth = headers.get(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER))
            return next.startCall(call, headers)
        }
    }

    private val server = InProcessServerBuilder.forName(name)
        .addService(ServerInterceptors.intercept(fake, captureAuth)).build().start()

    private fun client(deadline: Duration = Duration.ofSeconds(2)) =
        InventoryStockLevels(InProcessChannelBuilder.forName(name).build(), { "service-token" }, deadline)

    @AfterTest
    fun stop() {
        server.shutdownNow()
    }

    @Test
    fun `reads the level and sends the service token`() {
        val level = client().level(store, milk)
        assertEquals(16, level?.onHand)
        assertEquals(2, level?.reserved)
        assertEquals("Bearer service-token", lastAuth)
    }

    @Test
    fun `unknown product is null`() {
        assertNull(client().level(store, UUID.randomUUID()))
    }

    @Test
    fun `errors and slow answers become StockUnavailable`() {
        fail = Status.UNAVAILABLE
        assertFailsWith<StockUnavailableException> { client().level(store, milk) }
        fail = null
        delayMs = 500
        assertFailsWith<StockUnavailableException> { client(Duration.ofMillis(50)).level(store, milk) }
    }
}
