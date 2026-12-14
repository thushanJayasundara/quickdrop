package com.quickdrop.notification.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quickdrop.notification.adapter.in.websocket.OfferFanOut;
import com.quickdrop.notification.adapter.in.websocket.RiderRegistry;
import com.quickdrop.notification.adapter.in.websocket.SubscriptionRegistry;
import com.quickdrop.notification.adapter.in.websocket.TrackingWebSocketHandler;
import com.quickdrop.notification.adapter.in.websocket.UpdateFanOut;
import com.quickdrop.notification.adapter.out.redis.RedisOfferPublisher;
import com.quickdrop.notification.adapter.out.redis.RedisUpdatePublisher;
import com.quickdrop.notification.application.port.in.TrackOrderUseCase;
import com.quickdrop.notification.application.port.in.WatchOffersUseCase;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * {@code /ws/tracking} for the browser, and the Redis subscription that feeds it.
 *
 * <p>Allowed origins matter because of the BFF: the browser's cookie opens the socket, so a page
 * on another site must not be able to open one in the user's name (cross-site WebSocket hijacking).
 */
@Configuration
@EnableWebSocket
class WebSocketConfig implements WebSocketConfigurer {

    private final TrackingWebSocketHandler handler;
    private final SecurityProperties security;

    WebSocketConfig(TrackingWebSocketHandler handler, SecurityProperties security) {
        this.handler = handler;
        this.security = security;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws/tracking")
                .setAllowedOriginPatterns(security.allowedOrigins().toArray(String[]::new));
    }

    @Configuration
    static class Beans {

        @Bean
        SubscriptionRegistry subscriptionRegistry() {
            return new SubscriptionRegistry(20);
        }

        @Bean
        RiderRegistry riderRegistry() {
            return new RiderRegistry();
        }

        @Bean
        TrackingWebSocketHandler trackingWebSocketHandler(TrackOrderUseCase tracking, SubscriptionRegistry registry,
                                                          WatchOffersUseCase offers, RiderRegistry riders,
                                                          ObjectMapper json, MeterRegistry meters) {
            return new TrackingWebSocketHandler(tracking, registry, offers, riders, json, meters);
        }

        @Bean
        RedisMessageListenerContainer updateListener(RedisConnectionFactory redis, SubscriptionRegistry registry,
                                                     RiderRegistry riders, ObjectMapper json, MeterRegistry meters) {
            var container = new RedisMessageListenerContainer();
            container.setConnectionFactory(redis);
            container.addMessageListener(new UpdateFanOut(registry, json, meters),
                    new ChannelTopic(RedisUpdatePublisher.CHANNEL));
            container.addMessageListener(new OfferFanOut(riders, json, meters),
                    new ChannelTopic(RedisOfferPublisher.CHANNEL));
            return container;
        }
    }
}
