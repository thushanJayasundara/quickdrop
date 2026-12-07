package com.quickdrop.order.adapter.out.venue

import com.quickdrop.order.application.UnknownVenueException
import com.quickdrop.order.application.VenueUnavailableException
import com.quickdrop.order.domain.Cents
import com.quickdrop.venue.grpc.v1.GetMenuQuoteRequest
import com.quickdrop.venue.grpc.v1.GetMenuQuoteResponse
import com.quickdrop.venue.grpc.v1.GetMyVenuesRequest
import com.quickdrop.venue.grpc.v1.GetMyVenuesResponse
import com.quickdrop.venue.grpc.v1.MenuItem
import com.quickdrop.venue.grpc.v1.Venue
import com.quickdrop.venue.grpc.v1.VenueServiceGrpc
import io.grpc.Contexts
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.ServerInterceptors
import io.grpc.Status
import io.grpc.Context
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.StreamObserver
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The client against a fake venue-service in memory: token passing and error mapping. */
class VenueGrpcClientTest {
    private val kuja = UUID.randomUUID()
    private val burger = UUID.randomUUID()
    private val seenTokens = mutableListOf<String?>()
    private val calls = AtomicInteger()
    private var failWith: Status? = null
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel

    private val fakeVenueService = object : VenueServiceGrpc.VenueServiceImplBase() {
        override fun getMenuQuote(request: GetMenuQuoteRequest, out: StreamObserver<GetMenuQuoteResponse>) {
            calls.incrementAndGet()
            seenTokens += TOKEN.get()
            failWith?.let { return out.onError(it.asRuntimeException()) }
            if (request.venueId != kuja.toString()) return out.onError(Status.NOT_FOUND.asRuntimeException())
            out.onNext(
                GetMenuQuoteResponse.newBuilder()
                    .setVenue(Venue.newBuilder().setId(kuja.toString()).setName("Kuja Burger").setLat(60.2941).setLng(25.0412).setOpen(true).setPrepMinutes(15))
                    .addItems(MenuItem.newBuilder().setId(burger.toString()).setName("Cheeseburger").setPriceCents(1290).setAvailable(true))
                    .build(),
            )
            out.onCompleted()
        }

        override fun getMyVenues(request: GetMyVenuesRequest, out: StreamObserver<GetMyVenuesResponse>) {
            seenTokens += TOKEN.get()
            out.onNext(GetMyVenuesResponse.newBuilder().addVenueIds(kuja.toString()).build())
            out.onCompleted()
        }
    }

    /** Reads the authorization header like venue-service's JwtServerInterceptor does. */
    private val readToken = object : ServerInterceptor {
        override fun <Q, R> interceptCall(call: ServerCall<Q, R>, headers: Metadata, next: ServerCallHandler<Q, R>): ServerCall.Listener<Q> =
            Contexts.interceptCall(Context.current().withValue(TOKEN, headers.get(AUTH)), call, headers, next)
    }

    @BeforeTest
    fun start() {
        val name = InProcessServerBuilder.generateName()
        server = InProcessServerBuilder.forName(name).directExecutor().addService(ServerInterceptors.intercept(fakeVenueService, readToken)).build().start()
        channel = InProcessChannelBuilder.forName(name).directExecutor().build()
    }

    @AfterTest
    fun stop() {
        channel.shutdownNow(); server.shutdownNow()
    }

    @Test
    fun `a quote carries the caller's own token and maps to the domain`() {
        val quote = VenueGrpcClient(channel).quote("customer-token", kuja, listOf(burger))

        assertEquals(listOf<String?>("Bearer customer-token"), seenTokens)
        assertEquals("Kuja Burger", quote.venue.name)
        assertEquals(15, quote.venue.prepMinutes)
        assertEquals(Cents(1290), quote.offers.single().price)
        assertEquals(setOf(kuja), VenueGrpcClient(channel).myVenues("kitchen-token"))
        assertEquals("Bearer kitchen-token", seenTokens.last())
    }

    @Test
    fun `an unknown restaurant and an unreachable venue-service are told apart`() {
        assertFailsWith<UnknownVenueException> { VenueGrpcClient(channel).quote("t", UUID.randomUUID(), listOf(burger)) }

        failWith = Status.UNAVAILABLE
        calls.set(0)
        assertFailsWith<VenueUnavailableException> { VenueGrpcClient(channel).quote("t", kuja, listOf(burger)) }
        assertEquals(2, calls.get(), "UNAVAILABLE is retried once (the call only reads)")

        failWith = Status.DEADLINE_EXCEEDED
        calls.set(0)
        assertFailsWith<VenueUnavailableException> { VenueGrpcClient(channel).quote("t", kuja, listOf(burger)) }
        assertEquals(1, calls.get(), "a timeout is not retried: the deadline is already spent")
    }

    private companion object {
        val AUTH: Metadata.Key<String> = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)
        val TOKEN: Context.Key<String?> = Context.key("token")
    }
}
