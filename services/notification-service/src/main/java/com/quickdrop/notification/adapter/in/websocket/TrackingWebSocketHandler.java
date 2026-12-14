package com.quickdrop.notification.adapter.in.websocket;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quickdrop.notification.application.ForbiddenOperationException;
import com.quickdrop.notification.application.TrackingNotFoundException;
import com.quickdrop.notification.application.port.in.TrackOrderUseCase;
import com.quickdrop.notification.application.port.in.TrackingUpdate;
import com.quickdrop.notification.application.port.in.WatchOffersUseCase;
import com.quickdrop.notification.domain.Viewer;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * The WebSocket endpoint {@code /ws/tracking}. The handshake was already authenticated by Spring
 * Security (Keycloak JWT, see config/SecurityConfig), so every session has a caller.
 *
 * <pre>
 * client → {"type":"subscribe","orderId":"…"}   server → {"type":"snapshot","order":{…}}  then {"type":"update","order":{…}} …
 * client → {"type":"unsubscribe","orderId":"…"}
 * client → {"type":"ping"}                       server → {"type":"pong"}
 * client → {"type":"watch-offers"}               server → {"type":"watching-offers"}  then {"type":"offer","offer":{…}} …
 * errors  → {"type":"error","orderId":"…","code":"NOT_FOUND|FORBIDDEN|BAD_REQUEST|TOO_MANY","message":"…"}
 * </pre>
 * NOT_FOUND right after checkout is normal (the first event is still on its way): retry in a second.
 * watch-offers is for couriers only, and always for their own offers (the token's subject).
 */
public class TrackingWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(TrackingWebSocketHandler.class);

    private final TrackOrderUseCase tracking;
    private final SubscriptionRegistry registry;
    private final WatchOffersUseCase offers;
    private final RiderRegistry riders;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final Map<String, Subscriber> subscribers = new ConcurrentHashMap<>();
    private final AtomicInteger open = new AtomicInteger();

    public TrackingWebSocketHandler(TrackOrderUseCase tracking, SubscriptionRegistry registry,
                                    WatchOffersUseCase offers, RiderRegistry riders,
                                    ObjectMapper json, MeterRegistry meters) {
        this.tracking = tracking;
        this.registry = registry;
        this.offers = offers;
        this.riders = riders;
        this.json = json;
        this.meters = meters;
        meters.gauge("notification_ws_sessions", open);
        meters.gauge("notification_ws_watched_orders", registry, SubscriptionRegistry::watchedOrders);
        meters.gauge("notification_ws_watching_couriers", riders, RiderRegistry::watchingCouriers);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        // A WebSocket session may not be written by two threads at once; the decorator queues
        // sends, and closes a client that stops reading (5 s or 64 KB behind) instead of blocking us.
        var safe = new ConcurrentWebSocketSessionDecorator(session, 5_000, 64 * 1024);
        subscribers.put(session.getId(), new SessionSubscriber(safe));
        open.incrementAndGet();
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
        Subscriber me = subscribers.get(session.getId());
        JsonNode in;
        try {
            in = json.readTree(message.getPayload());
        } catch (IOException e) {
            error(me, null, "BAD_REQUEST", "message must be JSON");
            return;
        }
        switch (in.path("type").asText()) {
            case "subscribe" -> subscribe(session, me, in);
            case "unsubscribe" -> orderId(me, in).ifPresent(id -> registry.unsubscribe(me, id));
            case "ping" -> send(me, Map.of("type", "pong"));
            case "watch-offers" -> watchOffers(session, me);
            default -> error(me, null, "BAD_REQUEST", "type must be subscribe, unsubscribe, watch-offers or ping");
        }
    }

    /** A courier's app asks to hear about orders offered to them. Only their own: the id comes from the token. */
    private void watchOffers(WebSocketSession session, Subscriber me) throws IOException {
        Viewer viewer = viewer(session);
        try {
            riders.watch(me, offers.offersFor(viewer));
            send(me, Map.of("type", "watching-offers"));
        } catch (ForbiddenOperationException e) {
            log.info("refused offers to {}", viewer.subject());
            error(me, null, "FORBIDDEN", "only couriers receive offers");
        }
    }

    private void subscribe(WebSocketSession session, Subscriber me, JsonNode in) throws IOException {
        var orderId = orderId(me, in);
        if (orderId.isEmpty()) {
            return;
        }
        UUID id = orderId.get();
        Viewer viewer = viewer(session);
        try {
            tracking.track(viewer, id); // may this caller watch it? (throws if not)
            if (!registry.subscribe(me, id)) {
                count("too_many");
                error(me, id, "TOO_MANY", "too many orders on one connection");
                return;
            }
            // Register first, then read the snapshot: an update in between is not missed.
            // (Clients ignore a message older than the one they show: compare updatedAt.)
            TrackingUpdate snapshot = tracking.track(viewer, id);
            count("ok");
            send(me, message("snapshot", snapshot));
        } catch (TrackingNotFoundException e) {
            count("not_found");
            error(me, id, "NOT_FOUND", "no news for this order yet, try again in a second");
        } catch (ForbiddenOperationException e) {
            count("forbidden");
            log.info("refused to show order {} to {}", id, viewer.subject());
            error(me, id, "FORBIDDEN", "you may not watch this order");
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Subscriber me = subscribers.remove(session.getId());
        if (me != null) {
            registry.remove(me);
            riders.remove(me);
            open.decrementAndGet();
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.debug("transport error on {}: {}", session.getId(), exception.getMessage());
    }

    // ------------------------------------------------------------------------------ helpers

    /** The caller from the verified token: subject + Keycloak realm roles (ROLE_X → X). */
    static Viewer viewer(WebSocketSession session) {
        if (!(session.getPrincipal() instanceof Authentication auth)) {
            return new Viewer("", Set.of());
        }
        Set<String> roles = auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(a -> a.startsWith("ROLE_"))
                .map(a -> a.substring("ROLE_".length()))
                .collect(Collectors.toSet());
        return new Viewer(auth.getName(), roles);
    }

    private java.util.Optional<UUID> orderId(Subscriber me, JsonNode in) throws IOException {
        try {
            return java.util.Optional.of(UUID.fromString(in.path("orderId").asText()));
        } catch (IllegalArgumentException e) {
            error(me, null, "BAD_REQUEST", "orderId must be a UUID");
            return java.util.Optional.empty();
        }
    }

    private Map<String, Object> message(String type, TrackingUpdate order) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("order", order);
        return m;
    }

    private void error(Subscriber me, UUID orderId, String code, String text) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "error");
        if (orderId != null) {
            m.put("orderId", orderId);
        }
        m.put("code", code);
        m.put("message", text);
        send(me, m);
    }

    private void send(Subscriber me, Object body) throws IOException {
        me.send(json.writeValueAsString(body));
    }

    private void count(String result) {
        meters.counter("notification_ws_subscribe_total", "result", result).increment();
    }

    /** Adapts a WebSocket session to the registry's Subscriber. */
    record SessionSubscriber(WebSocketSession session) implements Subscriber {
        @Override
        public String id() {
            return session.getId();
        }

        @Override
        public void send(String text) throws IOException {
            if (session.isOpen()) {
                session.sendMessage(new TextMessage(text));
            }
        }
    }
}
