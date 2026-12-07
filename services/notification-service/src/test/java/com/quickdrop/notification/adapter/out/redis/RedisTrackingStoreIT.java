package com.quickdrop.notification.adapter.out.redis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.quickdrop.notification.domain.CourierPosition;
import com.quickdrop.notification.domain.DeliveryStatus;
import com.quickdrop.notification.domain.OrderStatus;
import com.quickdrop.notification.domain.OrderTracking;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The Redis adapter against a real Redis (the Lua scripts only run there). */
class RedisTrackingStoreIT {

    static final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);
    static LettuceConnectionFactory factory;
    static StringRedisTemplate template;
    static RedisTrackingStore store;

    static final Instant T0 = Instant.parse("2026-12-07T10:00:00Z");

    @BeforeAll
    static void start() {
        redis.start();
        factory = new LettuceConnectionFactory(redis.getHost(), redis.getMappedPort(6379));
        factory.afterPropertiesSet();
        template = new StringRedisTemplate(factory);
        ObjectMapper json = JsonMapper.builder().findAndAddModules().build();
        store = new RedisTrackingStore(template, json, Duration.ofHours(24));
    }

    @AfterAll
    static void stop() {
        factory.destroy();
        redis.stop();
    }

    static OrderTracking tracking(UUID order) {
        return OrderTracking.start(order, UUID.randomUUID(), UUID.randomUUID(), OrderStatus.PACKED, T0)
                .withDelivery(DeliveryStatus.ASSIGNED, "courier-1", T0.plusSeconds(300), T0.plusSeconds(1))
                .withCourierPosition("courier-1", new CourierPosition(60.29, 25.05, T0.plusSeconds(2)));
    }

    @Test
    void roundTrip() {
        UUID order = UUID.randomUUID();
        OrderTracking t = tracking(order).withVersion(1);

        assertThat(store.save(t, 0)).isTrue();

        assertThat(store.find(order)).contains(t);
        assertThat(store.find(UUID.randomUUID())).isEmpty();
        assertThat(template.getExpire(RedisTrackingStore.ORDER_KEY + order)).isBetween(86_000L, 86_400L);
    }

    @Test
    void theVersionCheckLetsOnlyOneWriterWin() {
        UUID order = UUID.randomUUID();
        OrderTracking v1 = tracking(order).withVersion(1);
        assertThat(store.save(v1, 0)).isTrue();
        assertThat(store.save(v1, 0)).as("creating it again").isFalse();

        OrderTracking delivered = v1.withDelivery(DeliveryStatus.DELIVERED, "courier-1", null, T0.plusSeconds(900));
        assertThat(store.save(delivered.withVersion(2), 1)).as("first writer from version 1").isTrue();
        assertThat(store.save(v1.withVersion(2), 1)).as("second writer from version 1 is stale").isFalse();

        assertThat(store.find(order).map(OrderTracking::deliveryStatus)).contains(DeliveryStatus.DELIVERED);
    }

    @Test
    void courierLinksAreRemovedOnlyByTheirOwnOrder() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        store.linkCourier("courier-9", first);
        assertThat(store.orderForCourier("courier-9")).contains(first);

        store.linkCourier("courier-9", second); // the courier took the next job
        store.unlinkCourier("courier-9", first); // a late event about the first job
        assertThat(store.orderForCourier("courier-9")).as("the newer link stays").contains(second);

        store.unlinkCourier("courier-9", second);
        assertThat(store.orderForCourier("courier-9")).isEqualTo(Optional.empty());
    }
}
