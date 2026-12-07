package com.quickdrop.venue.adapter.`in`.grpc

import com.quickdrop.venue.adapter.`in`.auth.TestTokens
import com.quickdrop.venue.application.InMemoryVenues
import com.quickdrop.venue.application.VenueService
import com.quickdrop.venue.domain.Cents
import com.quickdrop.venue.domain.GeoPoint
import com.quickdrop.venue.domain.MenuItem
import com.quickdrop.venue.domain.StaffEmail
import com.quickdrop.venue.domain.Venue
import com.quickdrop.venue.grpc.v1.GetMenuQuoteRequest
import com.quickdrop.venue.grpc.v1.GetMyVenuesRequest
import com.quickdrop.venue.grpc.v1.VenueServiceGrpc
import com.quickdrop.venue.telemetry.Metrics
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerInterceptors
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.MetadataUtils
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The real gRPC stack in memory (no network): token interceptor, service, protobuf. */
class VenueGrpcServiceTest {
    private val repo = InMemoryVenues()
    private val kuja = Venue(UUID.randomUUID(), "Kuja Burger", "burgers", "Tikkurilantie 10", GeoPoint(60.2941, 25.0412), open = true, prepMinutes = 15)
    private val burger = MenuItem(UUID.randomUUID(), kuja.id, "Cheeseburger", "", "burgers", Cents(1290), available = true)
    private val fries = MenuItem(UUID.randomUUID(), kuja.id, "Fries", "", "sides", Cents(450), available = false)
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel

    @BeforeTest
    fun start() {
        repo.insert(kuja); repo.insert(burger); repo.insert(fries)
        repo.invite(kuja.id, StaffEmail.of("venue@quickdrop.dev"))
        val name = InProcessServerBuilder.generateName()
        server = InProcessServerBuilder.forName(name).directExecutor()
            .addService(ServerInterceptors.intercept(VenueGrpcService(VenueService(repo, repo, repo)), JwtServerInterceptor(TestTokens.verifier), Metrics().grpcInterceptor()))
            .build().start()
        channel = InProcessChannelBuilder.forName(name).directExecutor().build()
    }

    @AfterTest
    fun stop() {
        channel.shutdownNow()
        server.shutdownNow()
    }

    private fun stub(token: String?): VenueServiceGrpc.VenueServiceBlockingStub {
        val headers = Metadata()
        if (token != null) headers.put(JwtServerInterceptor.AUTHORIZATION, "Bearer $token")
        return VenueServiceGrpc.newBlockingStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
    }

    @Test
    fun `a checkout quote has the restaurant, its location and the asked dishes`() {
        val answer = stub(TestTokens.token("CUSTOMER")).getMenuQuote(
            GetMenuQuoteRequest.newBuilder().setVenueId(kuja.id.toString())
                .addItemIds(burger.id.toString()).addItemIds(fries.id.toString()).addItemIds(UUID.randomUUID().toString()).build(),
        )
        assertEquals("Kuja Burger", answer.venue.name)
        assertEquals(60.2941, answer.venue.lat)
        assertEquals(true, answer.venue.open)
        assertEquals(mapOf("Cheeseburger" to true, "Fries" to false), answer.itemsList.associate { it.name to it.available })
        assertEquals(1290, answer.itemsList.first { it.name == "Cheeseburger" }.priceCents)
    }

    @Test
    fun `my venues come from the token, not from the request`() {
        val mine = stub(TestTokens.token("VENUE", subject = "veeti", email = "venue@quickdrop.dev")).getMyVenues(GetMyVenuesRequest.getDefaultInstance())
        assertEquals(listOf(kuja.id.toString()), mine.venueIdsList)
        val customer = stub(TestTokens.token("CUSTOMER", subject = "aino", email = "aino@quickdrop.dev")).getMyVenues(GetMyVenuesRequest.getDefaultInstance())
        assertEquals(emptyList(), customer.venueIdsList)
    }

    @Test
    fun `errors map to gRPC codes`() {
        fun code(token: String?, venueId: String) = assertFailsWith<StatusRuntimeException> {
            stub(token).getMenuQuote(GetMenuQuoteRequest.newBuilder().setVenueId(venueId).build())
        }.status.code

        assertEquals(Status.Code.UNAUTHENTICATED, code(null, kuja.id.toString()))
        assertEquals(Status.Code.UNAUTHENTICATED, code(TestTokens.token("CUSTOMER", signedByUs = false), kuja.id.toString()))
        assertEquals(Status.Code.INVALID_ARGUMENT, code(TestTokens.token("CUSTOMER"), "nope"))
        assertEquals(Status.Code.NOT_FOUND, code(TestTokens.token("CUSTOMER"), UUID.randomUUID().toString()))
    }
}
