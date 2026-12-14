package com.quickdrop.notification.adapter.in.websocket;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quickdrop.notification.application.port.in.DispatchEvent;
import com.quickdrop.notification.application.port.in.HandleEventsUseCase;
import com.quickdrop.notification.application.port.in.HandleOfferEventsUseCase;
import com.quickdrop.notification.application.port.in.OfferEvent;
import com.quickdrop.notification.application.port.in.OrderEvent;
import com.quickdrop.notification.domain.DeliveryStatus;
import com.quickdrop.notification.domain.OrderStatus;
import com.quickdrop.notification.support.TestJwts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A real WebSocket client against the running service, with real Redis (pub/sub) and real
 * signed JWTs. Kafka is not needed here: events are fed straight into the use case.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.kafka.listener.auto-startup=false", "spring.kafka.bootstrap-servers=localhost:1"})
@Import(TestJwts.Config.class)
class TrackingWebSocketIT {

    static final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);

    static {
        redis.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.data.redis.host", redis::getHost);
        r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @LocalServerPort
    int port;
    @Autowired
    HandleEventsUseCase events;
    @Autowired
    HandleOfferEventsUseCase offers;
    @Autowired
    ObjectMapper json;

    final List<WebSocketSession> open = new ArrayList<>();
    final UUID order = UUID.randomUUID();
    final UUID customer = UUID.randomUUID();
    static final UUID STORE = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @AfterEach
    void close() throws Exception {
        for (WebSocketSession s : open) {
            s.close();
        }
    }

    /** A connected client: what it receives goes into the queue. */
    record Client(WebSocketSession session, BlockingQueue<String> inbox) {
        void send(String text) throws Exception {
            session.sendMessage(new TextMessage(text));
        }
    }

    Client connect(String token, String origin) throws Exception {
        BlockingQueue<String> inbox = new LinkedBlockingQueue<>();
        WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (origin != null) {
            headers.setOrigin(origin);
        }
        WebSocketSession session = new StandardWebSocketClient().execute(new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession s, TextMessage message) {
                inbox.add(message.getPayload());
            }
        }, headers, URI.create("ws://localhost:" + port + "/ws/tracking")).get(5, TimeUnit.SECONDS);
        open.add(session);
        return new Client(session, inbox);
    }

    JsonNode next(Client c) throws Exception {
        String raw = c.inbox().poll(10, TimeUnit.SECONDS);
        assertThat(raw).as("a message within 10 s").isNotNull();
        return json.readTree(raw);
    }

    void packed() {
        events.onOrderEvent(new OrderEvent("OrderPacked", order, customer, STORE, OrderStatus.PACKED, Instant.now()));
    }

    @Test
    void theCustomerGetsASnapshotThenLiveUpdates() throws Exception {
        packed();
        Client c = connect(TestJwts.token(customer.toString(), "CUSTOMER"), "http://localhost:8080");

        c.send("{\"type\":\"subscribe\",\"orderId\":\"" + order + "\"}");
        JsonNode snapshot = next(c);
        assertThat(snapshot.path("type").asText()).isEqualTo("snapshot");
        assertThat(snapshot.path("order").path("stage").asText()).isEqualTo("PACKED");

        // an event handled anywhere → Redis pub/sub → this socket
        events.onDispatchEvent(new DispatchEvent("CourierAssigned", order, "c0ffee00-0000-4000-8000-000000000001",
                DeliveryStatus.ASSIGNED, 155, Instant.now()));
        JsonNode update = next(c);
        assertThat(update.path("type").asText()).isEqualTo("update");
        assertThat(update.path("order").path("stage").asText()).isEqualTo("COURIER_ASSIGNED");
        assertThat(update.path("order").path("courierEta").asText()).isNotBlank();
    }

    @Test
    void anotherCustomerIsRefused() throws Exception {
        packed();
        Client stranger = connect(TestJwts.token(UUID.randomUUID().toString(), "CUSTOMER"), null);

        stranger.send("{\"type\":\"subscribe\",\"orderId\":\"" + order + "\"}");
        JsonNode error = next(stranger);
        assertThat(error.path("code").asText()).isEqualTo("FORBIDDEN");

        // and gets nothing later either
        events.onOrderEvent(new OrderEvent("OrderHandedOver", order, customer, STORE, OrderStatus.HANDED_OVER, Instant.now()));
        assertThat(stranger.inbox().poll(1, TimeUnit.SECONDS)).isNull();
    }

    @Test
    void storeStaffMayWatchAnyOrder() throws Exception {
        packed();
        Client picker = connect(TestJwts.token("picker-1", "PICKER"), null);
        picker.send("{\"type\":\"subscribe\",\"orderId\":\"" + order + "\"}");
        assertThat(next(picker).path("type").asText()).isEqualTo("snapshot");
    }

    @Test
    void badRequestsGetClearErrors() throws Exception {
        Client c = connect(TestJwts.token(customer.toString(), "CUSTOMER"), null);

        c.send("not json");
        assertThat(next(c).path("code").asText()).isEqualTo("BAD_REQUEST");
        c.send("{\"type\":\"subscribe\",\"orderId\":\"nope\"}");
        assertThat(next(c).path("code").asText()).isEqualTo("BAD_REQUEST");
        c.send("{\"type\":\"subscribe\",\"orderId\":\"" + UUID.randomUUID() + "\"}");
        assertThat(next(c).path("code").asText()).isEqualTo("NOT_FOUND");
        c.send("{\"type\":\"ping\"}");
        assertThat(next(c).path("type").asText()).isEqualTo("pong");
    }

    @Test
    void aCourierHearsOnlyTheirOwnOffers() throws Exception {
        String aino = "c0ffee00-0000-4000-8000-000000000001";
        String bea = "c0ffee00-0000-4000-8000-000000000002";
        Client ainoApp = connect(TestJwts.token(aino, "COURIER"), null);
        Client beaApp = connect(TestJwts.token(bea, "COURIER"), null);
        ainoApp.send("{\"type\":\"watch-offers\"}");
        beaApp.send("{\"type\":\"watch-offers\"}");
        assertThat(next(ainoApp).path("type").asText()).isEqualTo("watching-offers");
        assertThat(next(beaApp).path("type").asText()).isEqualTo("watching-offers");

        UUID assignment = UUID.randomUUID();
        offers.onOfferEvent(new OfferEvent("CourierOffered", assignment, order, "GROCERY", aino, null, null,
                352, 646, 0, 646, Instant.now().plusSeconds(30), Instant.now()));
        JsonNode offer = next(ainoApp);
        assertThat(offer.path("type").asText()).isEqualTo("offer");
        assertThat(offer.path("offer").path("state").asText()).isEqualTo("OPEN");
        assertThat(offer.path("offer").path("payCents").asLong()).isEqualTo(352);
        assertThat(beaApp.inbox().poll(1, TimeUnit.SECONDS)).as("bea must not see aino's offer").isNull();

        offers.onOfferEvent(new OfferEvent("OfferDeclined", assignment, order, "GROCERY", aino, null, "EXPIRED",
                0, 0, 0, 0, null, Instant.now()));
        JsonNode closed = next(ainoApp);
        assertThat(closed.path("offer").path("state").asText()).isEqualTo("CLOSED");
        assertThat(closed.path("offer").path("reason").asText()).isEqualTo("EXPIRED");
    }

    @Test
    void aCustomerCannotWatchOffers() throws Exception {
        Client c = connect(TestJwts.token(customer.toString(), "CUSTOMER"), null);
        c.send("{\"type\":\"watch-offers\"}");
        assertThat(next(c).path("code").asText()).isEqualTo("FORBIDDEN");
    }

    @Test
    void noTokenNoSocket() {
        assertThatThrownBy(() -> connect(null, null)).hasStackTraceContaining("401");
    }

    @Test
    void aPageFromAnotherSiteCannotOpenASocket() {
        // cross-site WebSocket hijacking: the Origin header is checked at the handshake
        assertThatThrownBy(() -> connect(TestJwts.token(customer.toString(), "CUSTOMER"), "https://evil.example"))
                .hasStackTraceContaining("403");
    }
}
