package com.quickdrop.replenishment.telemetry

import io.micrometer.core.instrument.Counter
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry

/**
 * The service's Prometheus metrics, scraped from GET /metrics. Micrometer is the JVM's standard
 * metrics facade (Spring Boot uses it too): names with dots become underscores in Prometheus.
 */
class Metrics(val registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)) {

    /** inventory.stock messages by what happened: SALE_RECORDED, DUPLICATE, DELIVERY_RECEIVED, IGNORED. */
    fun stockEvent(outcome: String) =
        Counter.builder("replenishment.stock.events").description("inventory.stock messages handled, by outcome")
            .tag("outcome", outcome.lowercase()).register(registry).increment()

    /** Messages parked in inventory.stock.dlq. Should stay at 0; alert on any increase. */
    fun deadLetter() =
        Counter.builder("replenishment.dead.letters").description("messages sent to the DLQ")
            .register(registry).increment()

    /** Purchase order events that reached Kafka: created, approved, cancelled, received. */
    fun purchaseOrderEvent(eventType: String) =
        Counter.builder("replenishment.purchase.order.events").description("purchase order events published to Kafka")
            .tag("event", eventType).register(registry).increment()

    fun outboxFailure() =
        Counter.builder("replenishment.outbox.publish.failures").description("failed outbox publish rounds (retried)")
            .register(registry).increment()
}
