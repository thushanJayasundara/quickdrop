package com.quickdrop.venue.adapter.`in`.grpc

import com.quickdrop.venue.application.VenueNotFoundException
import com.quickdrop.venue.application.VenueService
import com.quickdrop.venue.domain.MenuItem as DomainItem
import com.quickdrop.venue.domain.Venue as DomainVenue
import com.quickdrop.venue.grpc.v1.GetMenuQuoteRequest
import com.quickdrop.venue.grpc.v1.GetMenuQuoteResponse
import com.quickdrop.venue.grpc.v1.GetMyVenuesRequest
import com.quickdrop.venue.grpc.v1.GetMyVenuesResponse
import com.quickdrop.venue.grpc.v1.MenuItem
import com.quickdrop.venue.grpc.v1.Venue
import com.quickdrop.venue.grpc.v1.VenueServiceGrpc
import io.grpc.Status
import io.grpc.stub.StreamObserver
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * The gRPC door for order-service: protobuf in, use case, protobuf out. No business rules here.
 * The caller (from [JwtServerInterceptor]) is the user order-service is acting for: their token
 * is passed on, so ownership is checked against the real person, not against order-service.
 */
class VenueGrpcService(private val service: VenueService) : VenueServiceGrpc.VenueServiceImplBase() {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun getMenuQuote(request: GetMenuQuoteRequest, responseObserver: StreamObserver<GetMenuQuoteResponse>) = answer(responseObserver) {
        val quote = service.quote(uuid(request.venueId, "venue_id"), request.itemIdsList.map { uuid(it, "item_id") })
        GetMenuQuoteResponse.newBuilder().setVenue(toProto(quote.venue)).addAllItems(quote.items.map(::toProto)).build()
    }

    override fun getMyVenues(request: GetMyVenuesRequest, responseObserver: StreamObserver<GetMyVenuesResponse>) = answer(responseObserver) {
        val caller = JwtServerInterceptor.CALLER.get()
        GetMyVenuesResponse.newBuilder().addAllVenueIds(service.myVenues(caller.toActor()).map { it.id.toString() }).build()
    }

    private fun <T> answer(out: StreamObserver<T>, block: () -> T) {
        try {
            out.onNext(block())
            out.onCompleted()
        } catch (e: IllegalArgumentException) {
            out.onError(Status.INVALID_ARGUMENT.withDescription(e.message).asRuntimeException())
        } catch (e: VenueNotFoundException) {
            out.onError(Status.NOT_FOUND.withDescription(e.message).asRuntimeException())
        } catch (e: Exception) {
            log.error("gRPC call failed", e)
            out.onError(Status.INTERNAL.withDescription("internal error").asRuntimeException())
        }
    }

    private fun uuid(raw: String, field: String): UUID =
        runCatching { UUID.fromString(raw) }.getOrElse { throw IllegalArgumentException("$field must be a UUID, got '$raw'") }

    private fun toProto(v: DomainVenue): Venue = Venue.newBuilder()
        .setId(v.id.toString()).setName(v.name).setAddress(v.address)
        .setLat(v.location.lat).setLng(v.location.lng)
        .setOpen(v.open).setPrepMinutes(v.prepMinutes)
        .build()

    private fun toProto(i: DomainItem): MenuItem = MenuItem.newBuilder()
        .setId(i.id.toString()).setName(i.name).setPriceCents(i.price.value).setAvailable(i.available)
        .build()
}
