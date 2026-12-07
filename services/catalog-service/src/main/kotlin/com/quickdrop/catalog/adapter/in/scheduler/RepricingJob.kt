package com.quickdrop.catalog.adapter.`in`.scheduler

import com.quickdrop.catalog.application.CatalogService
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * An inbound adapter driven by time instead of a request: prices change on their own when a
 * campaign starts or ends, or a markdown runs out at the end of its best-before day.
 *
 * Every tick handles the window (watermark, now]. The watermark lives only in memory:
 *  - At startup it is [lookback] in the past, so boundaries missed while the service was down
 *    (or a crash right after a campaign was saved) are caught up.
 *  - A failed tick keeps the watermark, so the same window is tried again.
 *  - Handling a window twice, or from two instances, is harmless: repricing an up-to-date price
 *    changes nothing, and optimistic locking settles races.
 */
class RepricingJob(
    private val service: CatalogService,
    private val clock: Clock,
    private val interval: Duration = Duration.ofSeconds(30),
    lookback: Duration = Duration.ofHours(24),
    private val onRepriced: (Int) -> Unit = {},
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)
    private val running = AtomicBoolean(true)

    @Volatile
    var watermark: Instant = clock.instant().minus(lookback)
        private set

    /** One tick. Returns how many selling prices moved. */
    fun runOnce(): Int {
        val to = clock.instant()
        val moved = service.repriceDue(watermark, to)
        watermark = to // only after success
        if (moved > 0) log.info("repriced {} shelf price(s) for campaign or markdown changes", moved)
        onRepriced(moved)
        return moved
    }

    /** Blocks until [stop]; run it on its own thread. */
    fun run() {
        log.info("repricing job started, every {} s", interval.seconds)
        while (running.get()) {
            try {
                runOnce()
            } catch (e: Exception) {
                log.warn("repricing failed, will retry the same window", e)
            }
            try {
                Thread.sleep(interval.toMillis())
            } catch (e: InterruptedException) {
                running.set(false)
            }
        }
        log.info("repricing job stopped")
    }

    fun stop() = running.set(false)

    override fun close() = stop()
}
