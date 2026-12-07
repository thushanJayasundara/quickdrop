package com.quickdrop.venue.adapter.`in`.auth

import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Date

/**
 * Keycloak-shaped tokens signed with a key made for the test run: tests never need a running
 * Keycloak (golden rule 7). A second, foreign key signs tokens that must be refused.
 */
object TestTokens {
    const val ISSUER = "http://localhost:8081/realms/quickdrop"
    private fun rsa(): Algorithm {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        return Algorithm.RSA256(keys.public as RSAPublicKey, keys.private as RSAPrivateKey)
    }
    private val ours = rsa()
    private val foreign = rsa()

    val verifier: JWTVerifier = JWT.require(ours).withIssuer(ISSUER).build()

    fun token(
        vararg roles: String, subject: String = "kc-user-1", email: String? = null, emailVerified: Boolean = true,
        expiresIn: Long = 300, signedByUs: Boolean = true,
    ): String =
        JWT.create().withIssuer(ISSUER).withSubject(subject)
            .withClaim("realm_access", mapOf("roles" to roles.toList()))
            .withClaim("email", email).withClaim("email_verified", emailVerified)
            .withExpiresAt(Date.from(Instant.now().plusSeconds(expiresIn)))
            .sign(if (signedByUs) ours else foreign)
}
