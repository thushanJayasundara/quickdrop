package com.quickdrop.bff;

import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.client.web.server.WebSessionServerOAuth2AuthorizedClientRepository;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.csrf;

/** Security, routing and token relay, end to end inside the gateway. */
class GatewayIT extends GatewayTestBase {

    @Autowired
    ApplicationContext context;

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
    void theLoginUsesPkceAndAHardenedSessionCookie() {
        web.get().uri("/oauth2/authorization/keycloak").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value(HttpHeaders.LOCATION, location -> assertThat(location)
                        .startsWith("http://localhost:8081/realms/quickdrop/protocol/openid-connect/auth")
                        .contains("client_id=bff-gateway")
                        .contains("code_challenge=")
                        .contains("code_challenge_method=S256"))
                // the login started a session (it remembers the PKCE secret until Keycloak answers)
                .expectCookie().exists("QD_SESSION")
                .expectCookie().httpOnly("QD_SESSION", true)
                .expectCookie().sameSite("QD_SESSION", "Lax");
    }

    @Test
    void loggedInCallsAreForwardedWithTheTokenAndWithoutTheCookie() throws InterruptedException {
        web.mutateWith(user("alice", "CUSTOMER"))
                .get().uri("/api/catalog/stores/s-1/products/p-1/price")
                .cookie("QD_SESSION", "browser-session-id")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().exists("X-RateLimit-Remaining") // the rate limiter counted this call
                .expectBody().jsonPath("$.from").isEqualTo("catalog");

        RecordedRequest request = forwarded();
        assertThat(request.getPath()).isEqualTo("/api/catalog/stores/s-1/products/p-1/price");
        assertThat(request.getHeader(HttpHeaders.AUTHORIZATION)).isEqualTo("Bearer " + SIMULATED_ACCESS_TOKEN);
        assertThat(request.getHeader(HttpHeaders.COOKIE)).as("the session cookie must stay at the gateway").isNull();
    }

    @Test
    void meShowsTheUserAndTheirRoles() {
        web.mutateWith(user("ann", "ADMIN", "PICKER"))
                .get().uri("/api/me").exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.username").isEqualTo("ann")
                .jsonPath("$.email").isEqualTo("ann@quickdrop.dev")
                .jsonPath("$.roles").isEqualTo(List.of("ADMIN", "PICKER"));
    }

    @Test
    void writesNeedTheCsrfToken() throws InterruptedException {
        // A form on another site could make the browser send this POST with our cookie: refused.
        web.mutateWith(user("adam", "ADMIN"))
                .post().uri("/api/catalog/products").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"sku\":\"X\"}").exchange()
                .expectStatus().isForbidden();

        // Our own page sends the X-XSRF-TOKEN header: allowed and forwarded.
        web.mutateWith(user("adam", "ADMIN")).mutateWith(csrf())
                .post().uri("/api/catalog/products").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"sku\":\"X\"}").exchange()
                .expectStatus().isOk();
        assertThat(forwarded().getMethod()).isEqualTo("POST");
    }

    @Test
    void logoutEndsTheKeycloakSessionToo() {
        // a single-page app gets the Keycloak logout URL as JSON and goes there itself
        web.mutateWith(user("lea", "CUSTOMER")).mutateWith(csrf())
                .post().uri("/logout").accept(MediaType.APPLICATION_JSON).exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.logoutUrl").value(url -> assertThat((String) url)
                        .startsWith("http://localhost:8081/realms/quickdrop/protocol/openid-connect/logout")
                        .contains("id_token_hint=id-token-of-lea")
                        .contains("client_id=bff-gateway")
                        .contains("post_logout_redirect_uri="));

        // a plain browser form is redirected there
        web.mutateWith(user("lea", "CUSTOMER")).mutateWith(csrf())
                .post().uri("/logout").exchange()
                .expectStatus().is3xxRedirection()
                .expectHeader().value(HttpHeaders.LOCATION, location -> assertThat(location).contains("/openid-connect/logout"));
    }

    @Test
    void logoutNeedsTheCsrfTokenToo() {
        // otherwise any site could log our users out
        web.mutateWith(user("lea", "CUSTOMER")).post().uri("/logout").exchange().expectStatus().isForbidden();
    }

    @Test
    void tokensAreKeptInTheSessionInRedis() {
        assertThat(context.getBean("authorizedClientRepository"))
                .isInstanceOf(WebSessionServerOAuth2AuthorizedClientRepository.class);
    }

    @Test
    void theDemoPageIsPublicAndSetsTheCsrfCookie() {
        web.get().uri("/").exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_HTML)
                // readable by our page (not HttpOnly), so it can send it back as X-XSRF-TOKEN
                .expectCookie().exists("XSRF-TOKEN")
                .expectCookie().httpOnly("XSRF-TOKEN", false);
    }

    @Test
    void aWebSocketWithoutLoginGets401NotARedirect() {
        web.get().uri("/ws/tracking").exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    void healthIsPublic() {
        web.get().uri("/actuator/health").exchange().expectStatus().isOk();
    }
}
