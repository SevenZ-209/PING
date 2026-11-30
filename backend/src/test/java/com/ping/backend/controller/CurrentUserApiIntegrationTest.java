package com.ping.backend.controller;

import com.ping.backend.config.properties.JwtProperties;
import com.ping.backend.service.EmailSender;
import com.ping.backend.service.JwtTokenService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class CurrentUserApiIntegrationTest {

    private static final String URL = "/api/v1/users/me";

    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");

    static {
        postgres.start();
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JwtEncoder jwtEncoder;

    @Autowired
    private JwtProperties jwtProperties;

    @MockitoBean
    private EmailSender emailSender;

    private final List<UUID> createdUsers = new ArrayList<>();

    private UUID createUser(String displayName, boolean verified) {
        UUID id = UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO users (id, email, password_hash, display_name, email_verified_at)
                VALUES (:id, :email, 'test-hash', :name,
                        CASE WHEN :verified THEN CURRENT_TIMESTAMP ELSE NULL END)
                """)
                .param("id", id)
                .param("email", email(id))
                .param("name", displayName)
                .param("verified", verified)
                .update();
        createdUsers.add(id);
        return id;
    }

    @AfterEach
    void cleanup() {
        for (UUID id : createdUsers) {
            jdbcClient.sql("DELETE FROM users WHERE id = :id").param("id", id).update();
        }
    }

    private String email(UUID id) {
        return id + "@example.com";
    }

    private String token(UUID id) {
        return jwtTokenService.generateAccessToken(id).token();
    }

    private ResultActions request(String token) throws Exception {
        return mockMvc.perform(get(URL).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    private ResultActions expectUser(ResultActions result, UUID id, String name, boolean verified)
            throws Exception {
        return result.andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$", aMapWithSize(4)))
                .andExpect(jsonPath("$.id").value(id.toString()))
                .andExpect(jsonPath("$.email").value(email(id)))
                .andExpect(jsonPath("$.displayName").value(name))
                .andExpect(jsonPath("$.emailVerified").value(verified));
    }

    private ResultActions expectUnauthorized(ResultActions result) throws Exception {
        return result.andExpect(status().isUnauthorized())
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("Authentication is required"));
    }

    @Test
    void currentUser_validToken_returnsOnlyPublicFieldsWithoutCachingOrSession() throws Exception {
        UUID id = createUser("PING User", true);
        var result = expectUser(request(token(id)), id, "PING User", true)
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string(HttpHeaders.PRAGMA, "no-cache"))
                .andReturn();
        assertThat(result.getRequest().getSession(false)).isNull();
    }

    @Test
    void currentUser_twoUsers_returnsOnlyAuthenticatedUser() throws Exception {
        UUID first = createUser("First User", true);
        UUID second = createUser("Second User", true);
        expectUser(request(token(first)), first, "First User", true);
        expectUser(request(token(second)), second, "Second User", true);
    }

    @Test
    void currentUser_profileChangedAfterTokenIssuance_returnsCurrentDatabaseValues() throws Exception {
        UUID id = createUser("Old Name", true);
        String accessToken = token(id);
        expectUser(request(accessToken), id, "Old Name", true);
        assertThat(jdbcClient.sql("UPDATE users SET display_name = :name WHERE id = :id")
                .param("name", "New Name").param("id", id).update()).isEqualTo(1);
        expectUser(request(accessToken), id, "New Name", true);
    }

    @Test
    void currentUser_missingToken_returns401() throws Exception {
        expectUnauthorized(mockMvc.perform(get(URL)));
    }

    @Test
    void currentUser_expiredToken_returns401() throws Exception {
        UUID id = createUser("PING User", true);
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject(id.toString())
                .issuer(jwtProperties.issuer())
                .audience(List.of(jwtProperties.audience()))
                .issuedAt(now.minusSeconds(1200))
                .expiresAt(now.minusSeconds(300))
                .build();
        String expired = jwtEncoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
        expectUnauthorized(request(expired));
    }

    @Test
    void currentUser_malformedToken_returns401() throws Exception {
        expectUnauthorized(request("not-a-jwt"));
    }

    @Test
    void currentUser_deletedUser_returns401() throws Exception {
        UUID id = createUser("Deleted User", true);
        String accessToken = token(id);
        expectUser(request(accessToken), id, "Deleted User", true);
        assertThat(jdbcClient.sql("DELETE FROM users WHERE id = :id")
                .param("id", id).update()).isEqualTo(1);
        expectUnauthorized(request(accessToken))
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, "Bearer"));
    }
}
