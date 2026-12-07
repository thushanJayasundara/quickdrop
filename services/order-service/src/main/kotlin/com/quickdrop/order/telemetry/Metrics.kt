package com.quickdrop.order.telemetry

import io.micrometer.core.instrument.Counter
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry

/** Prometheus metrics on GET /metrics. HTTP timings come from Ktor; these count the Kafka side. */
class Metrics(val registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)) {

    /** Order events that reached Kafka, by type (OrderPlaced, OrderAccepted, ...). */
    fun orderEvent(eventType: String) =
        Counter.builder("order.events.published").description("order events published to restaurant.orders")
            .tag("event", eventType).register(registry).increment()

    fun outboxFailure() =
        Counter.builder("order.outbox.publish.failures").description("failed outbox publish rounds (retried)")
            .register(registry).increment()

    /** courier.dispatch messages by outcome: applied, no_change, duplicate, unknown_order, ignored. */
    fun courierEvent(outcome: String) =
        Counter.builder("order.courier.events").description("courier.dispatch messages handled, by outcome")
            .tag("outcome", outcome.lowercase()).register(registry).increment()

    /** Messages parked in the DLQ. Should stay at 0; alert on any increase. */
    fun deadLetter() =
        Counter.builder("order.dead.letters").description("messages sent to the DLQ").register(registry).increment()
}
