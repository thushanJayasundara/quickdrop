package com.quickdrop.bff;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * The backend for frontend: the only door a browser uses.
 *
 * <pre>
 * browser ──session cookie──▶ bff-gateway ──Bearer JWT──▶ user / catalog / fulfillment / inventory / replenishment
 * </pre>
 *
 * The browser never sees a token (ADR 0004): it gets an HttpOnly cookie, the gateway keeps the
 * Keycloak tokens and adds the access token to every call it forwards (TokenRelay). The services
 * still validate the JWT themselves, so the gateway is a convenience, not the only check.
 */
@SpringBootApplication
public class BffGatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(BffGatewayApplication.class, args);
    }
}
