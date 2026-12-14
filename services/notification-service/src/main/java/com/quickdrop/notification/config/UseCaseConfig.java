package com.quickdrop.notification.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quickdrop.notification.adapter.in.kafka.EventDecoder;
import com.quickdrop.notification.adapter.in.kafka.EventListeners;
import com.quickdrop.notification.adapter.out.redis.RedisOfferPublisher;
import com.quickdrop.notification.adapter.out.redis.RedisTrackingStore;
import com.quickdrop.notification.adapter.out.redis.RedisUpdatePublisher;
import com.quickdrop.notification.application.port.in.HandleEventsUseCase;
import com.quickdrop.notification.application.port.in.HandleOfferEventsUseCase;
import com.quickdrop.notification.application.service.NotificationService;
import com.quickdrop.notification.application.service.OfferService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/** Wires the plain-Java core to its adapters (the only place that knows them all). */
@Configuration
public class UseCaseConfig {

    @Bean
    RedisTrackingStore trackingStore(StringRedisTemplate redis, ObjectMapper json,
                                     @Value("${quickdrop.tracking.ttl:24h}") Duration ttl) {
        return new RedisTrackingStore(redis, json, ttl);
    }

    @Bean
    RedisUpdatePublisher updatePublisher(StringRedisTemplate redis, ObjectMapper json) {
        return new RedisUpdatePublisher(redis, json);
    }

    @Bean
    NotificationService notificationService(RedisTrackingStore store, RedisUpdatePublisher publisher) {
        return new NotificationService(store, publisher);
    }

    @Bean
    RedisOfferPublisher offerPublisher(StringRedisTemplate redis, ObjectMapper json) {
        return new RedisOfferPublisher(redis, json);
    }

    @Bean
    OfferService offerService(RedisOfferPublisher publisher) {
        return new OfferService(publisher);
    }

    @Bean
    EventListeners eventListeners(HandleEventsUseCase events, HandleOfferEventsUseCase offers, ObjectMapper json) {
        return new EventListeners(events, offers, new EventDecoder(json));
    }
}
