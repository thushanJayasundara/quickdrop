package com.quickdrop.bff.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import static org.springframework.web.reactive.function.server.RequestPredicates.GET;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

/**
 * Serves the demo page at "/". Spring's automatic welcome page does not always kick in next to
 * the gateway's own handler mapping, so we map it explicitly.
 */
@Configuration
class DemoPageConfig {

    @Bean
    RouterFunction<ServerResponse> demoPage(@Value("classpath:/static/index.html") Resource page) {
        return route(GET("/"), request -> ServerResponse.ok().contentType(MediaType.TEXT_HTML).bodyValue(page));
    }
}
