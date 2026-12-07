package com.quickdrop.catalog.adapter.`in`.grpc

import com.quickdrop.catalog.adapter.`in`.auth.TestTokens
import com.quickdrop.catalog.application.CatalogService
import com.quickdrop.catalog.application.InMemoryCatalog
import com.quickdrop.catalog.application.MutableClock
import com.quickdrop.catalog.domain.Cents
import com.quickdrop.catalog.domain.Discount
import com.quickdrop.catalog.grpc.v1.CatalogServiceGrpc
import com.quickdrop.catalog.grpc.v1.GetPricesRequest
import com.quickdrop.catalog.grpc.v1.PriceSource
import com.quickdrop.catalog.telemetry.Metrics
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Server
import io.grpc.ServerInterceptors
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.MetadataUtils
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The real gRPC stack in memory (no network, no port): interceptor, service, protobuf. */
class CatalogGrpcServiceTest {
    private val clock = MutableClock(Instant.parse("2026-12-06T10:00:00Z"))
    private val repo = InMemoryCatalog()
    private val service = CatalogService(repo, repo, repo, repo, repo, clock)
    private val store = UUID.randomUUID()
    private val metrics = Metrics()
    private lateinit var server: Server
    private lateinit var channel: ManagedChannel

    @BeforeTest
    fun start() {
        val name = InProcessServerBuilder.generateName()
        server = InProcessServerBuilder.forName(name).directExecutor()
            .addService(ServerInterceptors.intercept(CatalogGrpcService(service), JwtServerInterceptor(TestTokens.verifier), metrics.grpcInterceptor()))
            .build().start()
        channel = InProcessChannelBuilder.forName(name).directExecutor().build()
    }

    @AfterTest
    fun stop() {
        channel.shutdownNow()
        server.shutdownNow()
    }

    private fun stub(token: String? = TestTokens.token("CUSTOMER")): CatalogServiceGrpc.CatalogServiceBlockingStub {
        val headers = Metadata()
        if (token != null) headers.put(JwtServerInterceptor.AUTHORIZATION, "Bearer $token")
        return CatalogServiceGrpc.newBlockingStub(channel).withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
    }

    private fun request(vararg products: Any) = GetPricesRequest.newBuilder()
        .setStoreId(store.toString()).addAllProductIds(products.map { it.toString() }).build()

    private fun statusOf(block: () -> Unit): Status.Code = assertFailsWith<StatusRuntimeException> { block() }.status.code

    @Test
    fun `prices come with name, sku and the was price of a campaign, unknown products are left out`() {
        val milk = service.createProduct("MILK-1L", "Milk 1 l", "dairy", 10).id
        val bread = service.createProduct("BREAD-1", "Rye bread", "bakery", 4).id
        service.setBasePrice(store, milk, Cents(249))
        service.setBasePrice(store, bread, Cents(300))
        clock.advance(Duration.ofDays(1))
        service.createCampaign("Weekend", milk, null, Discount.PercentOff(20), clock.now, clock.now.plus(Duration.ofDays(2)))

        val prices = stub().getPrices(request(milk, bread, UUID.randomUUID())).pricesList.associateBy { it.productId }

        assertEquals(2, prices.size)
        val m = prices.getValue(milk.toString())
        assertEquals("Milk 1 l", m.name)
        assertEquals("MILK-1L", m.sku)
        assertEquals(199, m.priceCents)
        assertEquals(249, m.basePriceCents)
        assertEquals(PriceSource.PRICE_SOURCE_CAMPAIGN, m.source)
        assertTrue(m.hasWasPriceCents())
        assertEquals(249, m.wasPriceCents)
        val b = prices.getValue(bread.toString())
        assertEquals(PriceSource.PRICE_SOURCE_BASE, b.source)
        assertFalse(b.hasWasPriceCents()) // optional field: absent, not 0
    }

    @Test
    fun `no token, a foreign token or an expired token is UNAUTHENTICATED`() {
        assertEquals(Status.Code.UNAUTHENTICATED, statusOf { stub(token = null).getPrices(request()) })
        assertEquals(Status.Code.UNAUTHENTICATED, statusOf { stub(TestTokens.token("ADMIN", signedByUs = false)).getPrices(request()) })
        assertEquals(Status.Code.UNAUTHENTICATED, statusOf { stub(TestTokens.token("ADMIN", expiresIn = -60)).getPrices(request()) })
    }

    @Test
    fun `bad ids and oversized batches are INVALID_ARGUMENT`() {
        assertEquals(Status.Code.INVALID_ARGUMENT, statusOf {
            stub().getPrices(GetPricesRequest.newBuilder().setStoreId("store-1").build())
        })
        assertEquals(Status.Code.INVALID_ARGUMENT, statusOf { stub().getPrices(request("not-a-uuid")) })
        val tooMany = (1..CatalogService.MAX_BATCH + 1).map { UUID.randomUUID() }.toTypedArray()
        assertEquals(Status.Code.INVALID_ARGUMENT, statusOf { stub().getPrices(request(*tooMany)) })
    }

    @Test
    fun `every call is timed by method and code, rejected ones too`() {
        stub().getPrices(request())
        runCatching { stub(token = null).getPrices(request()) }
        val scrape = metrics.registry.scrape()
        assertTrue(scrape.contains("""catalog_grpc_server_seconds_count{code="OK",method="GetPrices"} 1"""), scrape)
        assertTrue(scrape.contains("""catalog_grpc_server_seconds_count{code="UNAUTHENTICATED",method="GetPrices"} 1"""), scrape)
    }
}
