package it.bz.sta.feedback;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import it.bz.sta.feedback.auth.MsalTokenValidator;
import it.bz.sta.feedback.storage.PhotoStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * End-to-end sign-in and owner behaviour against a real PostgreSQL database.
 * Runs when TEST_DATABASE_URL (plus TEST_DATABASE_USER/PASSWORD) points at an
 * empty, disposable database, e.g. in CI.
 */
@SpringBootTest
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "TEST_DATABASE_URL", matches = ".+")
class SignInFlowIT {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("TEST_DATABASE_URL"));
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("TEST_DATABASE_USER", "postgres"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("TEST_DATABASE_PASSWORD", ""));
        registry.add("app.msal.client-id", () -> "client");
        registry.add("app.msal.allowed-tenant-ids", () -> "tenant");
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @MockitoBean MsalTokenValidator validator;
    @MockitoBean PhotoStorage storage;

    @BeforeEach
    void clean() {
        jdbc.update("delete from public.app_sessions");
        jdbc.update("delete from public.portal_user_management_events");
        jdbc.update("delete from public.portal_staff");
        jdbc.update("delete from auth.users");
    }

    private void tokenFor(String email, String oid) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "RS256").issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(600))
                .claim("tid", "tenant").claim("oid", oid).claim("preferred_username", email).claim("name", "Test").audience(List.of("client")).build();
        when(validator.validate(anyString())).thenReturn(jwt);
    }

    private MvcResult exchange(int status) throws Exception {
        return mvc.perform(post("/api/auth/msal/exchange").contentType(MediaType.APPLICATION_JSON).content("{\"idToken\":\"x\"}"))
                .andExpect(status().is(status)).andReturn();
    }

    @Test
    void configuredOwnerGetsEveryRightOnFirstMicrosoftSignIn() throws Exception {
        tokenFor("Numair.Ahmed@sta.bz.it", "owner-oid");
        MvcResult result = exchange(200);
        JsonNode body = mapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("access").path("users").asBoolean()).isTrue();
        assertThat(body.path("access").path("feedbackSettings").asBoolean()).isTrue();
        assertThat(result.getResponse().getHeader("Set-Cookie")).contains("FB_SESSION=").contains("HttpOnly");
        String session = body.path("sessionToken").asText();
        mvc.perform(get("/api/portal/users").header("Authorization", "Bearer " + session))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].is_owner").value(true));
    }

    @Test
    void personWithoutRightsIsRefusedButListedForTheOwner() throws Exception {
        tokenFor("someone@sta.bz.it", "someone-oid");
        exchange(403);
        assertThat(jdbc.queryForObject("select count(*) from auth.users where email = 'someone@sta.bz.it'", Integer.class)).isEqualTo(1);
    }

    @Test
    void migratedAccountKeepsIdAndPermissionsAndBindsIdentity() throws Exception {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into auth.users(id, email) values (?, 'staff@sta.bz.it')", id);
        jdbc.update("insert into public.portal_staff(user_id, is_active, can_manage_stops, can_manage_database, can_view_feedback) values (?, true, false, false, true)", id);
        tokenFor("STAFF@sta.bz.it", "staff-oid");
        JsonNode body = mapper.readTree(exchange(200).getResponse().getContentAsString());
        assertThat(body.path("user").path("id").asText()).isEqualTo(id.toString());
        assertThat(body.path("access").path("feedback").asBoolean()).isTrue();
        assertThat(body.path("access").path("users").asBoolean()).isFalse();
        // A different Microsoft identity using the same e-mail later is refused.
        tokenFor("staff@sta.bz.it", "attacker-oid");
        exchange(403);
    }

    @Test
    void previousSupabaseOwnerAccountNoLongerHasOwnerRights() throws Exception {
        jdbc.update("insert into auth.users(id, email) values ('bdee91d9-c969-4bd4-b336-8f7e780ead3e', 'numairahmed11@gmail.com')");
        tokenFor("numairahmed11@gmail.com", "old-owner");
        exchange(403);
    }

    @Test
    void deactivationTakesEffectImmediately() throws Exception {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into auth.users(id, email) values (?, 'temp@sta.bz.it')", id);
        jdbc.update("insert into public.portal_staff(user_id, is_active, can_manage_stops, can_manage_database, can_view_feedback) values (?, true, true, false, false)", id);
        tokenFor("temp@sta.bz.it", "temp-oid");
        String session = mapper.readTree(exchange(200).getResponse().getContentAsString()).path("sessionToken").asText();
        mvc.perform(get("/api/portal/access").header("Authorization", "Bearer " + session)).andExpect(jsonPath("$.stops").value(true));
        jdbc.update("update public.portal_staff set is_active = false where user_id = ?", id);
        mvc.perform(get("/api/portal/access").header("Authorization", "Bearer " + session)).andExpect(jsonPath("$.stops").value(false));
        mvc.perform(post("/api/portal/imports/stop-points").header("Authorization", "Bearer " + session)
                .contentType(MediaType.APPLICATION_JSON).content("{\"rows\":[{}]}")).andExpect(status().isForbidden());
    }
}
