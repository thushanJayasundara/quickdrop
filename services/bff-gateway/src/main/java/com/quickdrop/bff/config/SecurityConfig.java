package com.quickdrop.bff.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcReactiveOAuth2UserService;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.ReactiveOAuth2UserService;
import org.springframework.security.oauth2.client.web.server.DefaultServerOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.server.WebSessionServerOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.ServerAuthenticationEntryPoint;
import org.springframework.security.web.server.authentication.RedirectServerAuthenticationEntryPoint;
import org.springframework.security.web.server.authentication.logout.DelegatingServerLogoutHandler;
import org.springframework.security.web.server.authentication.logout.SecurityContextServerLogoutHandler;
import org.springframework.security.web.server.csrf.CookieServerCsrfTokenRepository;
import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.security.web.server.csrf.ServerCsrfTokenRequestAttributeHandler;
import org.springframework.security.web.server.csrf.XorServerCsrfTokenRequestAttributeHandler;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebSession;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/**
 * Who may pass the gateway, and how a browser logs in.
 *
 * <ul>
 *   <li>Login: OAuth2 authorization code flow with PKCE against Keycloak (client {@code bff-gateway}).
 *       Keycloak requires PKCE for this client; Spring adds it only for public clients by default,
 *       so the request resolver turns it on for our confidential client too.</li>
 *   <li>{@code /api/**} without a session: 401 problem JSON, so a single-page app can react.
 *       Any other page: redirect to the Keycloak login.</li>
 *   <li>CSRF: a session cookie is sent by the browser automatically, also on requests a
 *       malicious site makes. So every POST/PUT/DELETE must carry the XSRF-TOKEN cookie's value
 *       in the X-XSRF-TOKEN header, which another site cannot read.</li>
 *   <li>Logout (POST /logout, CSRF protected): clears our session in Redis, then ends the
 *       Keycloak session too.</li>
 *   <li>Tokens live in the user's session (Redis), not in this JVM's memory, so any gateway
 *       instance can relay them.</li>
 * </ul>
 */
@Configuration
@EnableWebFluxSecurity
class SecurityConfig {

    static final String LOGIN_PATH = "/oauth2/authorization/keycloak";

    @Bean
    SecurityWebFilterChain gatewaySecurity(ServerHttpSecurity http, ServerOAuth2AuthorizationRequestResolver pkce,
                                           @Value("${quickdrop.keycloak.public-url}") String keycloakPublicUrl,
                                           @Value("${spring.security.oauth2.client.registration.keycloak.client-id}") String clientId) {
        return http
                .authorizeExchange(ex -> ex
                        .pathMatchers("/actuator/health/**", "/actuator/prometheus").permitAll()
                        // the demo page itself is public: it asks /api/me and shows a "Log in" button
                        .pathMatchers("/", "/index.html", "/favicon.ico").permitAll()
                        .anyExchange().authenticated())
                .oauth2Login(login -> login.authorizationRequestResolver(pkce))
                .exceptionHandling(e -> e.authenticationEntryPoint(entryPoint()))
                .csrf(csrf -> csrf
                        .csrfTokenRepository(CookieServerCsrfTokenRepository.withHttpOnlyFalse())
                        .csrfTokenRequestHandler(new SpaCsrfTokenRequestHandler()))
                .logout(logout -> logout
                        .logoutHandler(new DelegatingServerLogoutHandler(
                                new SecurityContextServerLogoutHandler(), // forget who is logged in
                                // delete the session (and the tokens in it) from Redis
                                (exchange, auth) -> exchange.getExchange().getSession().flatMap(WebSession::invalidate)))
                        .logoutSuccessHandler(new KeycloakLogoutSuccessHandler(keycloakPublicUrl, clientId)))
                .build();
    }

    /** API calls and WebSocket handshakes get 401 JSON; page loads get sent to Keycloak. */
    private static ServerAuthenticationEntryPoint entryPoint() {
        ServerAuthenticationEntryPoint page = new RedirectServerAuthenticationEntryPoint(LOGIN_PATH);
        return (exchange, ex) -> ServerWebExchangeMatchers.pathMatchers("/api/**", "/ws/**").matches(exchange)
                .flatMap(match -> match.isMatch() ? unauthorized(exchange) : page.commence(exchange, ex));
    }

    private static Mono<Void> unauthorized(ServerWebExchange exchange) {
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(MediaType.APPLICATION_PROBLEM_JSON);
        byte[] body = """
                {"title":"Unauthorized","status":401,"detail":"log in first: GET %s"}"""
                .formatted(LOGIN_PATH).getBytes(StandardCharsets.UTF_8);
        return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
    }

    /**
     * Where a logged-in user's Keycloak tokens are kept: in their WebSession, which Spring Session
     * stores in Redis. The default would be a map in this JVM, so a second gateway instance (or a
     * restart) would have a logged-in user without tokens to relay.
     */
    @Bean
    ServerOAuth2AuthorizedClientRepository authorizedClientRepository() {
        return new WebSessionServerOAuth2AuthorizedClientRepository();
    }

    /** Adds PKCE (code_challenge, S256) to every authorization request. */
    @Bean
    ServerOAuth2AuthorizationRequestResolver pkceResolver(ReactiveClientRegistrationRepository clients) {
        var resolver = new DefaultServerOAuth2AuthorizationRequestResolver(clients);
        resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
        return resolver;
    }

    /**
     * After login, turns Keycloak's realm roles (from the access token) into authorities
     * ROLE_ADMIN, ROLE_CUSTOMER, ... so {@code /api/me} can show them.
     */
    @Bean
    ReactiveOAuth2UserService<OidcUserRequest, OidcUser> oidcUserService() {
        var delegate = new OidcReactiveOAuth2UserService();
        return request -> delegate.loadUser(request).<OidcUser>map(user -> {
            Set<GrantedAuthority> authorities = new HashSet<>(user.getAuthorities());
            KeycloakRoles.fromAccessToken(request.getAccessToken().getTokenValue())
                    .forEach(role -> authorities.add(new SimpleGrantedAuthority("ROLE_" + role)));
            return new DefaultOidcUser(authorities, user.getIdToken(), user.getUserInfo(), "preferred_username");
        });
    }

    /**
     * WebFlux creates the CSRF token lazily: without this filter the XSRF-TOKEN cookie would only
     * appear after the first refused POST. Subscribing on every request sets the cookie at once.
     */
    @Bean
    WebFilter csrfCookieWebFilter() {
        return (exchange, chain) -> {
            Mono<CsrfToken> token = exchange.getAttributeOrDefault(CsrfToken.class.getName(), Mono.empty());
            return token.then(chain.filter(exchange));
        };
    }

    /**
     * The header the SPA sends is the raw cookie value; a server-rendered form would send the
     * masked (XOR) value. Accept both: raw from the header, masked otherwise (BREACH protection).
     */
    static final class SpaCsrfTokenRequestHandler extends ServerCsrfTokenRequestAttributeHandler {
        private final ServerCsrfTokenRequestAttributeHandler xor = new XorServerCsrfTokenRequestAttributeHandler();

        @Override
        public void handle(ServerWebExchange exchange, Mono<CsrfToken> csrfToken) {
            xor.handle(exchange, csrfToken);
        }

        @Override
        public Mono<String> resolveCsrfTokenValue(ServerWebExchange exchange, CsrfToken csrfToken) {
            boolean fromHeader = exchange.getRequest().getHeaders().containsKey(csrfToken.getHeaderName());
            return fromHeader ? super.resolveCsrfTokenValue(exchange, csrfToken) : xor.resolveCsrfTokenValue(exchange, csrfToken);
        }
    }
}
