package com.quickdrop.bff;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.OidcLoginMutator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockOidcLogin;

/**
 * What every gateway test needs: the whole app in memory, a real Redis in Docker (sessions,
 * rate limits), a MockWebServer playing catalog-service, and logged-in users without Keycloak.
 * The containers start once and are shared by all test classes (singleton pattern).
 */
@SpringBootTest
@AutoConfigureWebTestClient
abstract class GatewayTestBase {

    static final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);
    static final MockWebServer catalog = new MockWebServer();

    static {
        redis.start();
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
    static void infrastructure(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("quickdrop.services.catalog", () -> "http://localhost:" + catalog.getPort());
    }

    @Autowired
    WebTestClient web;
    @Autowired
    ReactiveClientRegistrationRepository registrations;

    /**
     * The access token mockOidcLogin gives every simulated user. It also hands that token to the
     * token store the gateway reads, so TokenRelay forwards exactly this value.
     */
    static final String SIMULATED_ACCESS_TOKEN = "access-token";

    /** A Keycloak user logged in through the gateway, with realm roles and an access token to relay. */
    OidcLoginMutator user(String username, String... roles) {
        ClientRegistration keycloak = registrations.findByRegistrationId("keycloak").block();
        OidcIdToken idToken = OidcIdToken.withTokenValue("id-token-of-" + username)
                .subject("kc-" + username).claim("preferred_username", username)
                .claim("email", username + "@quickdrop.dev")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300))
                .build();
        var authorities = Arrays.stream(roles).map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList();
        return mockOidcLogin()
                .clientRegistration(keycloak)
                .oidcUser(new DefaultOidcUser(authorities, idToken, "preferred_username"));
    }

    /** Forget requests other tests left behind: the fake catalog is shared by all test classes. */
    @BeforeEach
    void forgetEarlierRequests() throws InterruptedException {
        while (catalog.takeRequest(10, TimeUnit.MILLISECONDS) != null) {
            // drop it
        }
    }

    /** The next request catalog received from the gateway. */
    RecordedRequest forwarded() throws InterruptedException {
        RecordedRequest request = catalog.takeRequest(5, TimeUnit.SECONDS);
        assertThat(request).as("the gateway forwarded nothing to catalog").isNotNull();
        return request;
    }
}
