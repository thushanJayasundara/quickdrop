package com.quickdrop.catalog.adapter.`in`.scheduler

import com.quickdrop.catalog.application.CatalogService
import com.quickdrop.catalog.application.InMemoryCatalog
import com.quickdrop.catalog.application.MutableClock
import com.quickdrop.catalog.domain.Cents
import com.quickdrop.catalog.domain.Discount
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class RepricingJobTest {
    private val clock = MutableClock(Instant.parse("2026-12-06T10:00:00Z"))
    private val repo = InMemoryCatalog()
    private val service = CatalogService(repo, repo, repo, repo, repo, clock)
    private val store = UUID.randomUUID()

    @Test
    fun `campaign start and end are applied on the next tick`() {
        val milk = service.createProduct("MILK-1L", "Milk 1 l", "dairy", 10).id
        service.setBasePrice(store, milk, Cents(249))
        val start = clock.now.plusSeconds(60)
        service.createCampaign("Flash", milk, null, Discount.FixedPrice(Cents(199)), start, start.plusSeconds(3600))
        val job = RepricingJob(service, clock, lookback = Duration.ZERO)

        assertEquals(0, job.runOnce())
        clock.now = start.plusSeconds(5)
        assertEquals(1, job.runOnce())
        assertEquals(Cents(199), service.price(store, milk).price)
        clock.now = start.plusSeconds(3600)
        assertEquals(1, job.runOnce())
        assertEquals(Cents(249), service.price(store, milk).price)
    }

    @Test
    fun `after a restart the lookback catches a campaign that started while the service was down`() {
        val milk = service.createProduct("MILK-1L", "Milk 1 l", "dairy", 10).id
        service.setBasePrice(store, milk, Cents(249))
        val start = clock.now.plusSeconds(60)
        service.createCampaign("Started while down", milk, null, Discount.PercentOff(20), start, start.plus(Duration.ofDays(2)))

        clock.now = start.plus(Duration.ofHours(3)) // the service was down for three hours
        val freshJob = RepricingJob(service, clock, lookback = Duration.ofHours(24))
        assertEquals(1, freshJob.runOnce())
        assertEquals(Cents(199), service.price(store, milk).price)
    }

    @Test
    fun `a failed tick keeps the watermark, so the window is tried again`() {
        val failing = InMemoryCatalog()
        val svc = CatalogService(failing, failing, failing, failing, failing, clock)
        val milk = svc.createProduct("MILK-1L", "Milk 1 l", "dairy", 10).id
        svc.setBasePrice(store, milk, Cents(249))
        val start = clock.now.plusSeconds(60)
        svc.createCampaign("Flash", milk, null, Discount.PercentOff(20), start, start.plusSeconds(3600))
        val job = RepricingJob(svc, clock, lookback = Duration.ZERO)
        val before = job.watermark

        clock.now = start.plusSeconds(1)
        failing.failNextSaves = 3 // three lost races: reprice gives up
        runCatching { job.runOnce() }
        assertEquals(before, job.watermark)

        assertEquals(1, job.runOnce()) // next tick, same window, now it works
        assertEquals(Cents(199), svc.price(store, milk).price)
    }
}
