package com.quickdrop.catalog.telemetry

import io.grpc.ForwardingServerCall
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Timer
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry

/**
 * The service's Prometheus metrics, scraped from GET /metrics (Micrometer, like replenishment and
 * Spring Boot). Names with dots become underscores in Prometheus, counters get "_total".
 */
class Metrics(val registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)) {

    /** inventory.stock messages by outcome: markdown_applied, not_applicable, duplicate, ignored. */
    fun inventoryEvent(outcome: String) =
        Counter.builder("catalog.inventory.events").description("inventory.stock messages handled, by outcome")
            .tag("outcome", outcome.lowercase()).register(registry).increment()

    /** Messages parked in the DLQ. Should stay at 0; alert on any increase. */
    fun deadLetter() =
        Counter.builder("catalog.dead.letters").description("messages sent to the DLQ")
            .register(registry).increment()

    /** PriceChanged events that reached Kafka. */
    fun priceEvent(eventType: String) =
        Counter.builder("catalog.price.events").description("price events published to Kafka")
            .tag("event", eventType).register(registry).increment()

    fun outboxFailure() =
        Counter.builder("catalog.outbox.publish.failures").description("failed outbox publish rounds (retried)")
            .register(registry).increment()

    /** Selling prices moved by the scheduler (campaign start/end, markdown ran out). */
    fun repriced(count: Int) =
        Counter.builder("catalog.repriced").description("prices changed by the repricing job")
            .register(registry).increment(count.toDouble())

    /** Times every gRPC call by method and status code, including the ones rejected for a bad token. */
    fun grpcInterceptor(): ServerInterceptor = object : ServerInterceptor {
        override fun <ReqT, RespT> interceptCall(
            call: ServerCall<ReqT, RespT>, headers: Metadata, next: ServerCallHandler<ReqT, RespT>,
        ): ServerCall.Listener<ReqT> {
            val sample = Timer.start(registry)
            val method = call.methodDescriptor.bareMethodName ?: call.methodDescriptor.fullMethodName
            val timed = object : ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
                override fun close(status: Status, trailers: Metadata) {
                    sample.stop(
                        Timer.builder("catalog.grpc.server").description("gRPC calls handled, by method and code")
                            .tag("method", method).tag("code", status.code.name)
                            .publishPercentileHistogram() // buckets, so Grafana can compute p95
                            .register(registry),
                    )
                    super.close(status, trailers)
                }
            }
            return next.startCall(timed, headers)
        }
    }
}
