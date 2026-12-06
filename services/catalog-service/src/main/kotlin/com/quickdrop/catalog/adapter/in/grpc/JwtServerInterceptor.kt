package com.quickdrop.catalog.adapter.`in`.grpc

import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.exceptions.JWTVerificationException
import com.quickdrop.catalog.adapter.`in`.auth.Caller
import io.grpc.Context
import io.grpc.Contexts
import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status

/**
 * Runs before every call of the service it wraps, like a servlet filter: no valid
 * "authorization: Bearer <token>" header → UNAUTHENTICATED, and the method never runs.
 * The caller is put in the gRPC Context, so a method can read it with [CALLER].
 */
class JwtServerInterceptor(private val verifier: JWTVerifier) : ServerInterceptor {

    override fun <ReqT, RespT> interceptCall(
        call: ServerCall<ReqT, RespT>,
        headers: Metadata,
        next: ServerCallHandler<ReqT, RespT>,
    ): ServerCall.Listener<ReqT> {
        val header = headers.get(AUTHORIZATION)
        if (header == null || !header.startsWith("Bearer ", ignoreCase = true)) {
            return reject(call, "missing bearer token")
        }
        val caller = try {
            Caller.of(verifier.verify(header.substring("Bearer ".length).trim()))
        } catch (e: JWTVerificationException) {
            return reject(call, "invalid or expired token")
        }
        return Contexts.interceptCall(Context.current().withValue(CALLER, caller), call, headers, next)
    }

    private fun <ReqT, RespT> reject(call: ServerCall<ReqT, RespT>, why: String): ServerCall.Listener<ReqT> {
        call.close(Status.UNAUTHENTICATED.withDescription(why), Metadata())
        return object : ServerCall.Listener<ReqT>() {} // ignores whatever the client still sends
    }

    companion object {
        val AUTHORIZATION: Metadata.Key<String> = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)
        val CALLER: Context.Key<Caller> = Context.key("caller")
    }
}
