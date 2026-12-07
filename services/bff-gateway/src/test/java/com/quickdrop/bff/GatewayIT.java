package com.quickdrop.bff;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.ReactiveOAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.OidcLoginMutator;

import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.csrf;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockOidcLogin;

/**
 * The whole gateway in memory: security, routing, token relay. A MockWebServer plays
 * catalog-service, so we can see exactly what the gateway forwards. No Keycloak needed:
 * the logged-in user is simulated with mockOidcLogin (golden rule 7).
 */
@SpringBootTest
@AutoConfigureWebTestClient
class GatewayIT {

    static final MockWebServer catalog = new MockWebServer();

    static {
        catalog.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                return new MockResponse().setResponseCode(200)
                        .setHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                        .setBody("{\"from\":\"catalog\"}");
            }
        });
        try {
            catalog.start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void routes(DynamicPropertyRegistry registry) {
        registry.add("quickdrop.services.catalog", () -> "http://localhost:" + catalog.getPort());
    }

    @AfterAll
    static void stop() throws IOException {
        catalog.shutdown();
    }

    @Autowired
    WebTestClient web;
    @Autowired
    ReactiveClientRegistrationRepository registrations;
    @Autowired
    ReactiveOAuth2AuthorizedClientService authorizedClients;

    /** A logged-in Keycloak user "alice" with realm roles, as our login turns them into authorities. */
    private OidcLoginMutator alice(String... roles) {
        ClientRegistration keycloak = registrations.findByRegistrationId("keycloak").block();
        OidcIdToken idToken = OidcIdToken.withTokenValue("id-token")
                .subject("kc-alice").claim("preferred_username", "alice").claim("name", "Alice Example")
                .claim("email", "alice@quickdrop.dev").issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300))
                .build();
        var authorities = java.util.Arrays.stream(roles).map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList();
        // The access token TokenRelay will forward. Saved where the gateway keeps logged-in users' tokens.
        var accessToken = new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "alice-access-token",
                Instant.now(), Instant.now().plusSeconds(300));
        authorizedClients.saveAuthorizedClient(new OAuth2AuthorizedClient(keycloak, "alice", accessToken),
                new TestingAuthenticationToken("alice", "n/a")).block();
        return mockOidcLogin()
                .clientRegistration(keycloak)
                .oidcUser(new DefaultOidcUser(authorities, idToken, "preferred_username"));
    }

    private RecordedRequest forwarded() throws InterruptedException {
        RecordedRequest request = catalog.takeRequest(5, TimeUnit.SECONDS);
        assertThat(request).as("the gateway forwarded nothing to catalog").isNotNull();
        return request;
    }

    @Test
    void apiCallsWithoutLoginGet401Json() {
        web.get().uri("/api/catalog/products").exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
                .expectBody().jsonPath("$.status").isEqualTo(401);
    }

    @Test
    void pagesWithoutLoginAreSentToTheKeycloakLogin() {
        web.get().uri("/some/page").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().valueEquals(HttpHeaders.LOCATION, "/oauth2/authorization/keycloak");
    }

    @Test
    void theLoginUsesPkceAgainstTheBrowserFacingKeycloak() {
        web.get().uri("/oauth2/authorization/keycloak").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value(HttpHeaders.LOCATION, location -> assertThat(location)
                        .startsWith("http://localhost:8081/realms/quickdrop/protocol/openid-connect/auth")
                        .contains("client_id=bff-gateway")
                        .contains("code_challenge=")
                        .contains("code_challenge_method=S256"));
    }

    @Test
    void loggedInCallsAreForwardedWithTheTokenAndWithoutTheCookie() throws InterruptedException {
        web.mutateWith(alice("CUSTOMER"))
                .get().uri("/api/catalog/stores/s-1/products/p-1/price")
                .cookie("SESSION", "browser-session-id")
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.from").isEqualTo("catalog");

        RecordedRequest request = forwarded();
        assertThat(request.getPath()).isEqualTo("/api/catalog/stores/s-1/products/p-1/price");
        assertThat(request.getHeader(HttpHeaders.AUTHORIZATION)).startsWith("Bearer ").hasSizeGreaterThan("Bearer ".length());
        assertThat(request.getHeader(HttpHeaders.COOKIE)).as("the session cookie must stay at the gateway").isNull();
    }

    @Test
    void meShowsTheUserAndTheirRoles() {
        web.mutateWith(alice("ADMIN", "PICKER"))
                .get().uri("/api/me").exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.username").isEqualTo("alice")
                .jsonPath("$.email").isEqualTo("alice@quickdrop.dev")
                .jsonPath("$.roles").isEqualTo(List.of("ADMIN", "PICKER"));
    }

    @Test
    void writesNeedTheCsrfToken() throws InterruptedException {
        // A form on another site could make the browser send this POST with our cookie: refused.
        web.mutateWith(alice("ADMIN"))
                .post().uri("/api/catalog/products").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"sku\":\"X\"}").exchange()
                .expectStatus().isForbidden();

        // Our own page sends the X-XSRF-TOKEN header: allowed and forwarded.
        web.mutateWith(alice("ADMIN")).mutateWith(csrf())
                .post().uri("/api/catalog/products").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"sku\":\"X\"}").exchange()
                .expectStatus().isOk();
        assertThat(forwarded().getMethod()).isEqualTo("POST");
    }

    @Test
    void healthIsPublic() {
        web.get().uri("/actuator/health").exchange().expectStatus().isOk();
    }
}
