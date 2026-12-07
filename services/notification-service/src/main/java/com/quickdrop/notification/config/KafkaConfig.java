package com.quickdrop.notification.config;

import com.quickdrop.notification.adapter.in.kafka.PoisonMessageException;
import org.apache.kafka.common.TopicPartition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * What happens when a listener throws: retry with backoff (200 ms, 400 ms), then park the
 * message in {@code <topic>.notification-service.dlq} with the error in headers, and move on,
 * so one bad message never blocks the ones behind it. Broken messages skip the retries.
 * Spring Boot picks up this bean for every @KafkaListener.
 */
@Configuration
public class KafkaConfig {

    static final String GROUP = "notification-service";

    @Bean
    CommonErrorHandler kafkaErrorHandler(KafkaTemplate<Object, Object> template) {
        var recoverer = new DeadLetterPublishingRecoverer(template,
                (record, ex) -> new TopicPartition(record.topic() + "." + GROUP + ".dlq", record.partition()));
        var backOff = new ExponentialBackOff(200, 2.0);
        backOff.setMaxAttempts(2); // 1 try + 2 retries
        var handler = new DefaultErrorHandler(recoverer, backOff);
        handler.addNotRetryableExceptions(PoisonMessageException.class, IllegalArgumentException.class);
        return handler;
    }
}
