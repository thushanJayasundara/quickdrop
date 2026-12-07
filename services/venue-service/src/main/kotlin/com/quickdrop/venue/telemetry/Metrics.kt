package com.quickdrop.venue.telemetry

import io.grpc.ForwardingServerCall
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import io.micrometer.core.instrument.Timer
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry

/** Prometheus metrics on GET /metrics: HTTP timings come from Ktor, gRPC timings from here. */
class Metrics(val registry: PrometheusMeterRegistry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)) {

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
                        Timer.builder("venue.grpc.server").description("gRPC calls handled, by method and code")
                            .tag("method", method).tag("code", status.code.name)
                            .publishPercentileHistogram()
                            .register(registry),
                    )
                    super.close(status, trailers)
                }
            }
            return next.startCall(timed, headers)
        }
    }
}
