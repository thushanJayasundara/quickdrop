package com.quickdrop.order.adapter.out.venue

import com.quickdrop.order.application.NotAllowedException
import com.quickdrop.order.application.UnknownVenueException
import com.quickdrop.order.application.VenueDirectory
import com.quickdrop.order.application.VenueQuote
import com.quickdrop.order.application.VenueUnavailableException
import com.quickdrop.order.domain.Cents
import com.quickdrop.order.domain.GeoPoint
import com.quickdrop.order.domain.MenuOffer
import com.quickdrop.order.domain.VenueSnapshot
import com.quickdrop.venue.grpc.v1.GetMenuQuoteRequest
import com.quickdrop.venue.grpc.v1.GetMyVenuesRequest
import com.quickdrop.venue.grpc.v1.VenueServiceGrpc
import io.grpc.Channel
import io.grpc.Grpc
import io.grpc.InsecureChannelCredentials
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.stub.MetadataUtils
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * venue-service over gRPC. Every call carries the CALLER's own token (the customer at checkout,
 * the kitchen user for their restaurants), so venue-service checks the real person. Every call
 * has a deadline: a slow venue-service must not hang a checkout.
 */
class VenueGrpcClient(channel: Channel, private val deadline: Duration = Duration.ofSeconds(2)) : VenueDirectory {
    private val stub = VenueServiceGrpc.newBlockingStub(channel)

    override fun quote(credentials: String, venueId: UUID, itemIds: Collection<UUID>): VenueQuote = call(venueId) {
        val answer = stub(credentials).getMenuQuote(
            GetMenuQuoteRequest.newBuilder().setVenueId(venueId.toString()).addAllItemIds(itemIds.map { it.toString() }).build(),
        )
        val v = answer.venue
        VenueQuote(
            VenueSnapshot(UUID.fromString(v.id), v.name, GeoPoint(v.lat, v.lng), v.open, v.prepMinutes),
            answer.itemsList.map { MenuOffer(UUID.fromString(it.id), it.name, Cents(it.priceCents), it.available) },
        )
    }

    override fun myVenues(credentials: String): Set<UUID> = call(null) {
        stub(credentials).getMyVenues(GetMyVenuesRequest.getDefaultInstance()).venueIdsList.map(UUID::fromString).toSet()
    }

    private fun stub(credentials: String): VenueServiceGrpc.VenueServiceBlockingStub {
        val headers = Metadata().apply { put(AUTHORIZATION, "Bearer $credentials") }
        return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
            .withDeadlineAfter(deadline.toMillis(), TimeUnit.MILLISECONDS)
    }

    /** Both calls only read, so one retry on "temporarily unavailable" is safe. */
    private fun <T> call(venueId: UUID?, block: () -> T): T {
        repeat(2) { attempt ->
            try {
                return block()
            } catch (e: StatusRuntimeException) {
                when (e.status.code) {
                    Status.Code.NOT_FOUND -> throw UnknownVenueException(venueId ?: UUID(0, 0))
                    Status.Code.INVALID_ARGUMENT -> throw IllegalArgumentException(e.status.description)
                    Status.Code.UNAUTHENTICATED, Status.Code.PERMISSION_DENIED -> throw NotAllowedException("venue-service refused the caller's token")
                    Status.Code.UNAVAILABLE -> if (attempt == 1) throw VenueUnavailableException(e)
                    else -> throw VenueUnavailableException(e) // DEADLINE_EXCEEDED, INTERNAL, ...: not worth waiting twice
                }
            }
        }
        error("unreachable")
    }

    companion object {
        private val AUTHORIZATION: Metadata.Key<String> = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)

        /** A plaintext channel to venue-service inside the Docker network ("venue-service:9084"). */
        fun channel(target: String): ManagedChannel = Grpc.newChannelBuilder(target, InsecureChannelCredentials.create()).build()
    }
}
