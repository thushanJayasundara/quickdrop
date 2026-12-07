package com.quickdrop.bff.config;

import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.security.Principal;
import java.util.Optional;

/**
 * Who a request "belongs to" for the rate limiter (RequestRateLimiter + Redis, token bucket).
 *
 * Per logged-in user, not per IP: many shop phones can share one IP (a store's Wi-Fi), and one
 * user must not be able to slow down everyone else. A bucket is kept in Redis, so the limit holds
 * across all gateway instances. Above the limit the gateway answers 429 Too Many Requests.
 */
@Configuration
class RateLimitConfig {

    @Bean
    KeyResolver userKeyResolver() {
        return exchange -> exchange.getPrincipal()
                .map(Principal::getName)
                .map(name -> "user:" + name)
                // every route needs a login, so this is a safety net; never an empty key
                // (an empty key would make the rate limiter refuse the request)
                .switchIfEmpty(Mono.fromSupplier(() -> "ip:" + Optional.ofNullable(exchange.getRequest().getRemoteAddress())
                        .map(InetSocketAddress::getHostString).orElse("unknown")));
    }
}
