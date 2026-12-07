package com.quickdrop.bff.config;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.server.DefaultServerRedirectStrategy;
import org.springframework.security.web.server.WebFilterExchange;
import org.springframework.security.web.server.authentication.logout.ServerLogoutSuccessHandler;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.nio.charset.StandardCharsets;

/**
 * After our session is gone, also end the user's session at Keycloak. Otherwise "log in" would
 * let them straight back in without a password (Keycloak still remembers them).
 *
 * Keycloak's logout URL (RP-initiated logout) gets the ID token as a hint and where to come back.
 * A browser form gets a 302 to it; a single-page app (Accept: application/json) gets the URL as
 * JSON and navigates there itself, because fetch() cannot follow a redirect to another site.
 */
public class KeycloakLogoutSuccessHandler implements ServerLogoutSuccessHandler {

    private final String endSessionUrl;
    private final String clientId;
    private final DefaultServerRedirectStrategy redirect = new DefaultServerRedirectStrategy();

    public KeycloakLogoutSuccessHandler(String keycloakPublicUrl, String clientId) {
        this.endSessionUrl = keycloakPublicUrl + "/realms/quickdrop/protocol/openid-connect/logout";
        this.clientId = clientId;
    }

    @Override
    public Mono<Void> onLogoutSuccess(WebFilterExchange webExchange, Authentication authentication) {
        ServerWebExchange exchange = webExchange.getExchange();
        URI logoutUrl = logoutUrl(exchange, authentication);
        if (exchange.getRequest().getHeaders().getAccept().contains(MediaType.APPLICATION_JSON)) {
            var response = exchange.getResponse();
            response.setStatusCode(HttpStatus.OK);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            byte[] body = ("{\"logoutUrl\":\"" + logoutUrl + "\"}").getBytes(StandardCharsets.UTF_8);
            return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
        }
        return redirect.sendRedirect(exchange, logoutUrl);
    }

    URI logoutUrl(ServerWebExchange exchange, Authentication authentication) {
        URI request = exchange.getRequest().getURI();
        String home = request.getScheme() + "://" + request.getAuthority() + "/";
        UriComponentsBuilder url = UriComponentsBuilder.fromUriString(endSessionUrl)
                .queryParam("client_id", clientId)
                .queryParam("post_logout_redirect_uri", home);
        if (authentication != null && authentication.getPrincipal() instanceof OidcUser user) {
            url.queryParam("id_token_hint", user.getIdToken().getTokenValue());
        }
        return url.encode().build().toUri();
    }
}
