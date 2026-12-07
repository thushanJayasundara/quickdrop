package com.quickdrop.catalog.adapter.`in`.grpc

import com.quickdrop.catalog.application.CatalogService
import com.quickdrop.catalog.application.PriceView
import com.quickdrop.catalog.domain.PriceSource
import com.quickdrop.catalog.grpc.v1.CatalogServiceGrpc
import com.quickdrop.catalog.grpc.v1.GetPricesRequest
import com.quickdrop.catalog.grpc.v1.GetPricesResponse
import com.quickdrop.catalog.grpc.v1.Price
import io.grpc.Status
import io.grpc.stub.StreamObserver
import org.slf4j.LoggerFactory
import java.util.UUID
import com.quickdrop.catalog.grpc.v1.PriceSource as ProtoSource

/**
 * The gRPC door: translates protobuf messages to a use case call and back. No business rules here.
 * gRPC runs each call on its own worker thread, so blocking JDBC below is fine.
 */
class CatalogGrpcService(private val service: CatalogService) : CatalogServiceGrpc.CatalogServiceImplBase() {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun getPrices(request: GetPricesRequest, responseObserver: StreamObserver<GetPricesResponse>) {
        try {
            val store = uuid(request.storeId, "store_id")
            val products = request.productIdsList.map { uuid(it, "product_id") }
            val views = service.prices(store, products)
            responseObserver.onNext(GetPricesResponse.newBuilder().addAllPrices(views.map(::toProto)).build())
            responseObserver.onCompleted()
        } catch (e: IllegalArgumentException) {
            responseObserver.onError(Status.INVALID_ARGUMENT.withDescription(e.message).asRuntimeException())
        } catch (e: Exception) {
            log.error("GetPrices failed", e)
            responseObserver.onError(Status.INTERNAL.withDescription("internal error").asRuntimeException())
        }
    }

    private fun uuid(raw: String, field: String): UUID =
        runCatching { UUID.fromString(raw) }.getOrElse { throw IllegalArgumentException("$field must be a UUID, got '$raw'") }

    private fun toProto(v: PriceView): Price {
        val b = Price.newBuilder()
            .setProductId(v.productId.toString())
            .setSku(v.sku)
            .setName(v.name)
            .setPriceCents(v.price.value)
            .setBasePriceCents(v.base.value)
            .setSource(
                when (v.source) {
                    PriceSource.BASE -> ProtoSource.PRICE_SOURCE_BASE
                    PriceSource.CAMPAIGN -> ProtoSource.PRICE_SOURCE_CAMPAIGN
                    PriceSource.MARKDOWN -> ProtoSource.PRICE_SOURCE_MARKDOWN
                },
            )
            .setLabel(v.label)
        v.wasPrice?.let { b.setWasPriceCents(it.value) }
        return b.build()
    }
}
