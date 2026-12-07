package com.quickdrop.bff;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** A tiny limit (1 request/s, bursts of 2) so the test hits it quickly. Buckets live in Redis. */
@TestPropertySource(properties = {"RATE_LIMIT_PER_SECOND=1", "RATE_LIMIT_BURST=2"})
class RateLimitIT extends GatewayTestBase {

    private HttpStatus call(String username) {
        return HttpStatus.valueOf(web.mutateWith(user(username, "CUSTOMER"))
                .get().uri("/api/catalog/products").exchange()
                .returnResult(String.class).getStatus().value());
    }

    @Test
    void aUserOverTheLimitGets429AndOthersAreNotAffected() {
        // Not "exactly the 3rd call": on a slow CI runner the first calls can take over a second,
        // and the bucket refills 1 token/s in the meantime. Fire quickly and expect a 429 soon.
        assertThat(call("bob")).isEqualTo(HttpStatus.OK);
        boolean limited = false;
        for (int i = 0; i < 20 && !limited; i++) {
            limited = call("bob") == HttpStatus.TOO_MANY_REQUESTS;
        }
        assertThat(limited).as("bob is limited after bursting past 2 requests").isTrue();

        assertThat(call("carol")).as("each user has their own bucket").isEqualTo(HttpStatus.OK);
    }
}
