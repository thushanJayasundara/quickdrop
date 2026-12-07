package com.quickdrop.notification.adapter.in.kafka;

import com.quickdrop.notification.adapter.out.redis.RedisTrackingStore;
import com.quickdrop.notification.adapter.out.redis.RedisUpdatePublisher;
import com.quickdrop.notification.domain.DeliveryStatus;
import com.quickdrop.notification.domain.OrderTracking;
import com.quickdrop.notification.domain.Stage;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The whole event side against real Kafka (same image as docker-compose) and Redis:
 * fulfillment and courier events in → one picture in Redis → updates on the pub/sub channel.
 */
@SpringBootTest
class EventPipelineIT {

    static final KafkaContainer kafka = new KafkaContainer("apache/kafka:3.8.0");
    static final GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(6379);
    static KafkaProducer<String, String> producer;

    static {
        kafka.start();
        redis.start();
        // like infra/kafka/create-topics.sh: auto-create is off in compose, so create them explicitly
        try (AdminClient admin = AdminClient.create(Map.of("bootstrap.servers", kafka.getBootstrapServers()))) {
            admin.createTopics(List.of("fulfillment.orders", "courier.dispatch", "courier.locations",
                            "fulfillment.orders.notification-service.dlq", "courier.dispatch.notification-service.dlq",
                            "courier.locations.notification-service.dlq").stream()
                    .map(t -> new NewTopic(t, 3, (short) 1)).toList()).all().get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        r.add("spring.data.redis.host", redis::getHost);
        r.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
    }

    @AfterAll
    static void close() {
        producer.close();
    }

    @Autowired
    RedisTrackingStore store;
    @Autowired
    RedisConnectionFactory redisFactory;

    static final String STORE = "11111111-1111-1111-1111-111111111111";
    static final String COURIER = "c0ffee00-0000-4000-8000-000000000001";

    static String envelope(String type, String aggregateId, String payload) {
        return """
                {"eventId":"%s","eventType":"%s","occurredAt":"%s","aggregateId":"%s","version":1,"payload":%s}"""
                .formatted(UUID.randomUUID(), type, Instant.now(), aggregateId, payload);
    }

    static String orderEvent(String type, UUID order, UUID customer, String status) {
        return envelope(type, order.toString(), """
                {"orderId":"%s","storeId":"%s","customerId":"%s","status":"%s","lines":[]}"""
                .formatted(order, STORE, customer, status));
    }

    static void send(String topic, String key, String value) {
        try {
            producer.send(new ProducerRecord<>(topic, key, value)).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void eventsFromBothServicesBuildOnePictureAndEveryChangeIsPublished() {
        List<String> published = new CopyOnWriteArrayList<>();
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(redisFactory);
        listeners.addMessageListener((message, pattern) -> published.add(new String(message.getBody())),
                new ChannelTopic(RedisUpdatePublisher.CHANNEL));
        listeners.afterPropertiesSet();
        listeners.start();
        await().atMost(Duration.ofSeconds(10)).until(listeners::isListening);

        UUID order = UUID.randomUUID();
        UUID customer = UUID.randomUUID();
        String placed = orderEvent("OrderPlaced", order, customer, "PLACED");
        send("fulfillment.orders", order.toString(), placed);
        send("fulfillment.orders", order.toString(), placed); // redelivery: no second update
        send("fulfillment.orders", order.toString(), orderEvent("OrderPacked", order, customer, "PACKED"));
        // In real life courier-service only assigns after "packed"; wait for it here, so every stage
        // shows up once. (The opposite order is covered by the unit tests.)
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(store.find(order).map(OrderTracking::stage)).contains(Stage.PACKED));
        send("courier.dispatch", order.toString(), envelope("CourierAssigned", order.toString(), """
                {"assignmentId":"%s","orderId":"%s","orderType":"GROCERY","pickupId":"%s","status":"ASSIGNED",
                 "courierId":"%s","distanceMeters":496,"etaSeconds":155}""".formatted(UUID.randomUUID(), order, STORE, COURIER)));

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(store.find(order).map(OrderTracking::stage)).contains(Stage.COURIER_ASSIGNED));
        assertThat(store.orderForCourier(COURIER)).contains(order);

        // Positions: this listener starts at the END of the topic, so keep sending until one is seen.
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
            send("courier.locations", COURIER, envelope("CourierLocationUpdated", COURIER, """
                    {"courierId":"%s","lat":60.2930,"lng":25.0460,"at":"%s"}""".formatted(COURIER, Instant.now())));
            assertThat(store.find(order).map(OrderTracking::courierPosition)).isPresent();
        });

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(published)
                .anyMatch(m -> m.contains("\"stage\":\"PLACED\""))
                .anyMatch(m -> m.contains("\"stage\":\"PACKED\""))
                .anyMatch(m -> m.contains("\"stage\":\"COURIER_ASSIGNED\"") && m.contains("\"courierPosition\":{")));
        assertThat(published.stream().filter(m -> m.contains("\"stage\":\"PLACED\""))).hasSize(1);
        listeners.stop();
    }

    @Test
    void deliveryEndsTheCourierLink() {
        UUID order = UUID.randomUUID();
        UUID customer = UUID.randomUUID();
        send("fulfillment.orders", order.toString(), orderEvent("OrderPacked", order, customer, "PACKED"));
        String courier = "c0ffee00-0000-4000-8000-000000000002";
        send("courier.dispatch", order.toString(), envelope("CourierAssigned", order.toString(), """
                {"orderId":"%s","status":"ASSIGNED","courierId":"%s","etaSeconds":120}""".formatted(order, courier)));
        send("courier.dispatch", order.toString(), envelope("DeliveryCompleted", order.toString(), """
                {"orderId":"%s","status":"DELIVERED","courierId":"%s"}""".formatted(order, courier)));

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(store.find(order).map(OrderTracking::deliveryStatus)).contains(DeliveryStatus.DELIVERED));
        assertThat(store.orderForCourier(courier)).isEmpty();
    }

    @Test
    void aBrokenMessageIsParkedInTheDeadLetterTopic() {
        String key = UUID.randomUUID().toString();
        send("fulfillment.orders", key, "{not json");

        try (var consumer = new KafkaConsumer<String, String>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "test-" + UUID.randomUUID(),
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class))) {
            consumer.subscribe(List.of("fulfillment.orders.notification-service.dlq"));
            List<ConsumerRecord<String, String>> found = new CopyOnWriteArrayList<>();
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(found::add);
                assertThat(found).anyMatch(r -> key.equals(r.key()) && "{not json".equals(r.value()));
            });
        }
    }
}
