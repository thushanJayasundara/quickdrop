package com.quickdrop.replenishment.adapter.out.inventory

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** Something that gives a bearer token for calls to other services. */
fun interface TokenSource {
    fun token(): String
}

/**
 * OAuth2 client credentials: this SERVICE logs in to Keycloak with its own id and secret.
 * Used when there is no user to act for, e.g. while handling a Kafka event.
 *
 * The token is cached and renewed 30 s before it expires, so Keycloak sees one request every few
 * minutes, not one per gRPC call.
 */
class ClientCredentialsTokens(
    private val tokenUrl: String,
    private val clientId: String,
    private val clientSecret: String,
    private val clock: Clock = Clock.systemUTC(),
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
) : TokenSource {

    @Serializable
    private data class TokenResponse(val access_token: String, val expires_in: Long)

    private val json = Json { ignoreUnknownKeys = true }
    private var cached: String? = null
    private var expiresAt: Instant = Instant.MIN

    @Synchronized
    override fun token(): String {
        val now = clock.instant()
        cached?.let { if (now.isBefore(expiresAt.minusSeconds(30))) return it }

        val form = "grant_type=client_credentials" +
            "&client_id=" + URLEncoder.encode(clientId, Charsets.UTF_8) +
            "&client_secret=" + URLEncoder.encode(clientSecret, Charsets.UTF_8)
        val request = HttpRequest.newBuilder(URI(tokenUrl))
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 200) { "Keycloak refused the service login (${response.statusCode()}): ${response.body()}" }

        val body = json.decodeFromString(TokenResponse.serializer(), response.body())
        cached = body.access_token
        expiresAt = now.plusSeconds(body.expires_in)
        return body.access_token
    }
}
