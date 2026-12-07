package com.quickdrop.order.adapter.`in`.auth

import com.auth0.jwk.JwkProvider
import com.quickdrop.order.application.Actor
import com.auth0.jwk.JwkProviderBuilder
import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.interfaces.Payload
import com.auth0.jwt.interfaces.RSAKeyProvider
import java.net.URI
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.TimeUnit

/** The caller, from a verified Keycloak token. Used by both the REST API and gRPC. */
data class Caller(val subject: String, val roles: Set<String>, val email: String?, val emailVerified: Boolean) {
    /** The core's view of the caller; [token] is passed on to venue-service as the caller's own credentials. */
    fun toActor(token: String) = Actor(subject, roles, token)

    companion object {
        /** Keycloak puts realm roles in realm_access.roles, and the email claims in every token of our clients. */
        fun of(payload: Payload): Caller {
            @Suppress("UNCHECKED_CAST")
            val roles = (payload.getClaim("realm_access").asMap()?.get("roles") as? List<Any?>)
                ?.filterIsInstance<String>()?.toSet() ?: emptySet()
            return Caller(
                payload.subject ?: "", roles,
                payload.getClaim("email").asString(),
                payload.getClaim("email_verified").asBoolean() ?: false,
            )
        }
    }
}

object Roles {
    const val ADMIN = "ADMIN"
    const val VENUE = "VENUE"       // restaurant staff
    const val CUSTOMER = "CUSTOMER"
    const val PICKER = "PICKER"
    const val COURIER = "COURIER"
}

/**
 * ONE token check for both doors (REST and gRPC), so they can never disagree on what a valid
 * token is: signed by Keycloak (public keys from its JWKS URL), right issuer, not expired.
 */
object Keycloak {
    fun jwks(url: String): JwkProvider = JwkProviderBuilder(URI(url).toURL())
        .cached(10, 24, TimeUnit.HOURS)     // keys are fetched once, not per request
        .rateLimited(10, 1, TimeUnit.MINUTES)
        .build()

    fun verifier(jwks: JwkProvider, issuer: String): JWTVerifier {
        // Picks the public key by the token's "kid", so Keycloak can rotate keys without a restart.
        val keys = object : RSAKeyProvider {
            override fun getPublicKeyById(keyId: String?): RSAPublicKey = jwks.get(keyId).publicKey as RSAPublicKey
            override fun getPrivateKey(): RSAPrivateKey? = null // we only verify, never sign
            override fun getPrivateKeyId(): String? = null
        }
        return JWT.require(Algorithm.RSA256(keys)).withIssuer(issuer).acceptLeeway(30).build()
    }
}
