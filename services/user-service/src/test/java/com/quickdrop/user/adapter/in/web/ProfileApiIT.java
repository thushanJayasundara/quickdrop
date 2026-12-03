package com.quickdrop.user.adapter.in.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quickdrop.user.support.TestJwts;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full HTTP → use case → Postgres path, with real signed JWTs and a real Postgres in Docker.
 */
@SpringBootTest(properties = "management.tracing.enabled=false")
@AutoConfigureMockMvc
@Testcontainers
@Import(TestJwts.Config.class)
class ProfileApiIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper json;

    private static String newUser() {
        return "kc-" + UUID.randomUUID();
    }

    private static String bearer(String token) {
        return "Bearer " + token;
    }

    @Test
    void rejectsRequestsWithoutToken() throws Exception {
        mvc.perform(get("/api/users/me")).andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsExpiredToken() throws Exception {
        mvc.perform(get("/api/users/me").header("Authorization", bearer(TestJwts.expiredToken(newUser(), "x@q.dev"))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsTokenFromAnotherIssuer() throws Exception {
        mvc.perform(get("/api/users/me").header("Authorization", bearer(TestJwts.tokenFromWrongIssuer(newUser(), "x@q.dev"))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void rejectsTokenSignedWithUnknownKey() throws Exception {
        mvc.perform(get("/api/users/me").header("Authorization", bearer(TestJwts.tokenSignedWithUnknownKey(newUser(), "x@q.dev"))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void healthIsPublic() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    void firstLoginCreatesProfileAndSecondReturnsTheSameOne() throws Exception {
        String token = TestJwts.token(newUser(), "Aino@Quickdrop.dev", "Aino Customer", "CUSTOMER");

        String firstId = read(mvc.perform(get("/api/users/me").header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("aino@quickdrop.dev"))
                .andExpect(jsonPath("$.role").value("CUSTOMER"))
                .andReturn()).get("id").asText();

        mvc.perform(get("/api/users/me").header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(firstId));
    }

    @Test
    void parallelFirstLoginsCreateOnlyOneProfile() throws Exception {
        String token = TestJwts.token(newUser(), "race@quickdrop.dev", "Race", "CUSTOMER");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<String>> calls = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                calls.add(() -> read(mvc.perform(get("/api/users/me").header("Authorization", bearer(token)))
                        .andExpect(status().isOk()).andReturn()).get("id").asText());
            }
            List<String> ids = new ArrayList<>();
            for (Future<String> f : pool.invokeAll(calls)) {
                ids.add(f.get());
            }
            assertThat(ids).hasSize(4).containsOnly(ids.get(0));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void updatesContactDetailsAndValidatesInput() throws Exception {
        String token = TestJwts.token(newUser(), "c@quickdrop.dev", "C", "CUSTOMER");

        mvc.perform(put("/api/users/me").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fullName\":\"Aino Virtanen\",\"phone\":\"+358401234567\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fullName").value("Aino Virtanen"))
                .andExpect(jsonPath("$.phone").value("+358401234567"));

        mvc.perform(put("/api/users/me").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fullName\":\"\"}"))
                .andExpect(status().isBadRequest());

        mvc.perform(put("/api/users/me").header("Authorization", bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fullName\":\"Aino\",\"phone\":\"call me\"}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.title").value("Business rule violated"));
    }

    @Test
    void addressLifecycle() throws Exception {
        String token = TestJwts.token(newUser(), "addr@quickdrop.dev", "Addr", "CUSTOMER");

        MvcResult created = addAddress(token, "Home", false)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.isDefault").value(true))
                .andReturn();
        String homeId = read(created).get("id").asText();
        String location = created.getResponse().getHeader("Location");
        assertThat(location).endsWith("/api/users/me/addresses/" + homeId);

        // The Location header must point to something that really exists.
        mvc.perform(get(URI.create(location).getPath()).header("Authorization", bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.label").value("Home"));

        String workId = json.readTree(addAddress(token, "Work", true)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.isDefault").value(true))
                .andReturn().getResponse().getContentAsString()).get("id").asText();

        mvc.perform(delete("/api/users/me/addresses/" + workId).header("Authorization", bearer(token)))
                .andExpect(status().isNoContent());

        mvc.perform(get("/api/users/me").header("Authorization", bearer(token)))
                .andExpect(jsonPath("$.addresses.length()").value(1))
                .andExpect(jsonPath("$.addresses[0].id").value(homeId))
                .andExpect(jsonPath("$.addresses[0].isDefault").value(true));

        mvc.perform(delete("/api/users/me/addresses/" + UUID.randomUUID()).header("Authorization", bearer(token)))
                .andExpect(status().isNotFound());
    }

    @Test
    void sixthAddressIsRejected() throws Exception {
        String token = TestJwts.token(newUser(), "many@quickdrop.dev", "Many", "CUSTOMER");
        for (int i = 0; i < 5; i++) {
            addAddress(token, "Place " + i, false).andExpect(status().isCreated());
        }

        addAddress(token, "One too many", false).andExpect(status().isUnprocessableEntity());
    }

    @Test
    void parallelAddsCanNeverExceedFiveAddresses() throws Exception {
        String token = TestJwts.token(newUser(), "race2@quickdrop.dev", "Race", "CUSTOMER");
        for (int i = 0; i < 4; i++) {
            addAddress(token, "Place " + i, false).andExpect(status().isCreated());
        }

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<Integer>> calls = List.of(
                    () -> addAddress(token, "Gym", false).andReturn().getResponse().getStatus(),
                    () -> addAddress(token, "Cabin", false).andReturn().getResponse().getStatus());
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : pool.invokeAll(calls)) {
                statuses.add(f.get());
            }
            // One wins (201). The other either lost the race (409) or came second and hit the rule (422).
            assertThat(statuses).containsOnlyOnce(201);
            assertThat(statuses).allMatch(s -> s == 201 || s == 409 || s == 422);
        } finally {
            pool.shutdownNow();
        }

        mvc.perform(get("/api/users/me").header("Authorization", bearer(token)))
                .andExpect(jsonPath("$.addresses.length()").value(5));
    }

    @Test
    void onlyAdminsAssignWorkplaces() throws Exception {
        String pickerToken = TestJwts.token(newUser(), "pia@quickdrop.dev", "Pia", "PICKER");
        String pickerId = read(mvc.perform(get("/api/users/me").header("Authorization", bearer(pickerToken)))
                .andReturn()).get("id").asText();
        String store = UUID.randomUUID().toString();
        String body = "{\"workplaceId\":\"" + store + "\"}";

        mvc.perform(put("/api/users/" + pickerId + "/workplace").header("Authorization", bearer(pickerToken))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());

        String adminToken = TestJwts.token(newUser(), "anna@quickdrop.dev", "Anna", "ADMIN", "CUSTOMER");
        mvc.perform(put("/api/users/" + pickerId + "/workplace").header("Authorization", bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workplaceId").value(store));
    }

    @Test
    void usersCannotReadOtherProfiles() throws Exception {
        String ownerToken = TestJwts.token(newUser(), "owner@quickdrop.dev", "Owner", "CUSTOMER");
        String ownerId = read(mvc.perform(get("/api/users/me").header("Authorization", bearer(ownerToken)))
                .andReturn()).get("id").asText();
        String otherToken = TestJwts.token(newUser(), "other@quickdrop.dev", "Other", "CUSTOMER");

        mvc.perform(get("/api/users/" + ownerId).header("Authorization", bearer(otherToken)))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/users/" + ownerId).header("Authorization", bearer(ownerToken)))
                .andExpect(status().isOk());
    }

    private org.springframework.test.web.servlet.ResultActions addAddress(String token, String label, boolean makeDefault)
            throws Exception {
        String body = """
                {"label":"%s","street":"Mannerheimintie 1","postalCode":"00100","city":"Helsinki",
                 "lat":60.17,"lng":24.94,"makeDefault":%s}
                """.formatted(label, makeDefault);
        return mvc.perform(post("/api/users/me/addresses").header("Authorization", bearer(token))
                .contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private JsonNode read(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString());
    }
}
