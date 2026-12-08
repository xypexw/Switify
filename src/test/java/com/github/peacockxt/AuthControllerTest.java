package com.github.peacockxt;

import com.github.peacockxt.infrastructure.constants.RedisKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code AuthController} ({@code /api/auth}).
 * Uses seeded users from {@code Database.sql} against real MySQL 8.4, Redis, RabbitMQ, and MinIO.
 */
class AuthControllerTest extends AbstractIntegrationTest {

    private static final String KNOWN_PASSWORD = "SeedUserPass123!";

    @Autowired
    private PasswordEncoder passwordEncoder;

    @BeforeEach
    void setKnownPasswordForSeedMarcus() {
        String encoded = passwordEncoder.encode(KNOWN_PASSWORD);
        jdbcTemplate.update(
                "UPDATE `user` SET password = ? WHERE user_id = ?",
                encoded, SeedData.USER_MARCUS_ADMIN
        );
    }

    /**
     * Verifies successful login issues JWT access/refresh tokens and caches both in Redis.
     *
     * <p><b>Request / Input:</b> {@code POST /api/auth/login} with JSON body
     * {@code {"username": "marcus.chen", "password": "SeedUserPass123!"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK} with non-blank {@code accessToken} and
     * {@code refreshToken}; Redis keys {@code peacockxt:session:token:{accessToken}} and
     * {@code peacockxt:session:refresh_token:{refreshToken}} store {@code "7650000000001"}.</p>
     */
    @Test
    void login_withValidCredentials_returnsJwtTokensAndStoresInRedis() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", SeedData.USERNAME_MARCUS,
                                "password", KNOWN_PASSWORD
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.refreshToken").isNotEmpty())
                .andReturn();

        var body = objectMapper.readTree(result.getResponse().getContentAsString());
        String accessToken = body.get("accessToken").asText();
        String refreshToken = body.get("refreshToken").asText();

        assertThat(accessToken.split("\\.")).hasSize(3);
        assertThat(refreshToken.split("\\.")).hasSize(3);
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.SESSION_TOKEN.build(accessToken)))
                .isEqualTo(String.valueOf(SeedData.USER_MARCUS_ADMIN));
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.REFRESH_TOKEN.build(refreshToken)))
                .isEqualTo(String.valueOf(SeedData.USER_MARCUS_ADMIN));
    }

    /**
     * Verifies login rejects an incorrect password for an existing seeded user.
     *
     * <p><b>Request / Input:</b> {@code POST /api/auth/login} with JSON body
     * {@code {"username": "marcus.chen", "password": "WrongPassword!"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 401 Unauthorized}.</p>
     */
    @Test
    void login_withWrongPassword_returns401Unauthorized() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", SeedData.USERNAME_MARCUS,
                                "password", "WrongPassword!"
                        ))))
                .andExpect(status().isUnauthorized());
    }

    /**
     * Verifies login rejects an unknown username.
     *
     * <p><b>Request / Input:</b> {@code POST /api/auth/login} with JSON body
     * {@code {"username": "nonexistent.user", "password": "SeedUserPass123!"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 401 Unauthorized}.</p>
     */
    @Test
    void login_withNonExistentUsername_returns401Unauthorized() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", "nonexistent.user",
                                "password", KNOWN_PASSWORD
                        ))))
                .andExpect(status().isUnauthorized());
    }

    /**
     * Verifies null or blank {@code password} returns HTTP {@code 401 Unauthorized} consistently
     * for both unknown and existing usernames (no NPE crash or username-enumeration oracle).
     *
     * <p><b>Request / Input:</b>
     * 1) {@code POST /api/auth/login} with {@code {"username": "nonexistent.user", "password": null}};
     * 2) {@code POST /api/auth/login} with {@code {"username": "marcus.chen", "password": null}};
     * 3) {@code POST /api/auth/login} with {@code {"username": "marcus.chen", "password": "   "}}.</p>
     * <p><b>Expected Output:</b> All three requests return HTTP {@code 401 Unauthorized}.</p>
     */
    @Test
    void login_nullOrBlankPassword_returns401ConsistentlyWithoutOracle() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nonexistent.user\",\"password\":null}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + SeedData.USERNAME_MARCUS + "\",\"password\":null}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + SeedData.USERNAME_MARCUS + "\",\"password\":\"   \"}"))
                .andExpect(status().isUnauthorized());
    }

    /**
     * Verifies {@code BANNED} accounts are rejected with HTTP {@code 403 Forbidden}
     * on both {@code POST /api/auth/login} and {@code POST /api/auth/refresh}.
     *
     * <p><b>Request / Input:</b> Login as {@code marcus.chen} while active to obtain a valid {@code refreshToken},
     * update {@code user.status = 'BANNED'}, then call {@code POST /api/auth/login} with valid credentials
     * and {@code POST /api/auth/refresh} with the previously issued {@code refreshToken}.</p>
     * <p><b>Expected Output:</b> Both {@code /api/auth/login} and {@code /api/auth/refresh} return
     * HTTP {@code 403 Forbidden}.</p>
     */
    @Test
    void loginAndRefresh_bannedUserAccount_returns403Forbidden() throws Exception {
        // 1) Issue a valid refresh token while the user is still active
        MvcResult loginRes = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", SeedData.USERNAME_MARCUS,
                                "password", KNOWN_PASSWORD
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        String refreshToken = objectMapper.readTree(loginRes.getResponse().getContentAsString())
                .get("refreshToken").asText();

        // 2) Ban the user in MySQL
        jdbcTemplate.update("UPDATE `user` SET status = 'BANNED' WHERE user_id = ?", SeedData.USER_MARCUS_ADMIN);

        // 3) Re-login with valid credentials -> 403 Forbidden
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", SeedData.USERNAME_MARCUS,
                                "password", KNOWN_PASSWORD
                        ))))
                .andExpect(status().isForbidden());

        // 4) Refreshing with previously issued token -> 403 Forbidden
        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("refreshToken", refreshToken))))
                .andExpect(status().isForbidden());
    }

    /**
     * Verifies refreshing an access token using a valid refresh token persisted in Redis.
     *
     * <p><b>Request / Input:</b> Login as {@code marcus.chen}, then send {@code POST /api/auth/refresh}
     * with JSON body {@code {"refreshToken": "<issuedRefreshToken>"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK} with a valid {@code accessToken} cached in Redis
     * and the exact same {@code refreshToken} returned (no token rotation).</p>
     */
    @Test
    void refresh_withValidRefreshToken_returnsAccessTokenAndReusesSameRefreshToken() throws Exception {
        MvcResult loginRes = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "username", SeedData.USERNAME_MARCUS,
                                "password", KNOWN_PASSWORD
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        String refreshToken = objectMapper.readTree(loginRes.getResponse().getContentAsString())
                .get("refreshToken").asText();

        MvcResult refreshRes = mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("refreshToken", refreshToken))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.refreshToken").value(refreshToken))
                .andReturn();

        String newAccessToken = objectMapper.readTree(refreshRes.getResponse().getContentAsString())
                .get("accessToken").asText();
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.SESSION_TOKEN.build(newAccessToken)))
                .isEqualTo(String.valueOf(SeedData.USER_MARCUS_ADMIN));
    }

    /**
     * Verifies refresh rejects an unknown or expired refresh token.
     *
     * <p><b>Request / Input:</b> {@code POST /api/auth/refresh} with JSON body
     * {@code {"refreshToken": "not-a-real-refresh-token"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 403 Forbidden}.</p>
     */
    @Test
    void refresh_withUnknownToken_returns403Forbidden() throws Exception {
        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("refreshToken", "not-a-real-refresh-token"))))
                .andExpect(status().isForbidden());
    }

    /**
     * Verifies null or blank {@code refreshToken} is rejected with HTTP {@code 403 Forbidden}
     * without querying the literal Redis key {@code peacockxt:session:refresh_token:null}.
     *
     * <p><b>Request / Input:</b> Seed Redis key {@code peacockxt:session:refresh_token:null = "7650000000001"},
     * then call {@code POST /api/auth/refresh} with {@code {"refreshToken": null}} and
     * {@code {"refreshToken": "   "}}.</p>
     * <p><b>Expected Output:</b> Both requests return HTTP {@code 403 Forbidden}.</p>
     */
    @Test
    void refresh_nullOrBlankRefreshToken_returns403AndIgnoresLiteralNullRedisKey() throws Exception {
        stringRedisTemplate.opsForValue().set(
                "peacockxt:session:refresh_token:null",
                String.valueOf(SeedData.USER_MARCUS_ADMIN)
        );

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":null}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/auth/refresh")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshToken\":\"   \"}"))
                .andExpect(status().isForbidden());
    }

    /**
     * Verifies deleting a user's custom avatar clears the DB column, evicts Redis user profile cache,
     * and deletes the old {@code avatars/...} object from MinIO public bucket.
     *
     * <p><b>Request / Input:</b> Put object {@code avatars/7650000000001/old.webp} in MinIO public bucket,
     * set {@code user.avatar_url} to that key, warm Redis profile cache, then send
     * {@code DELETE /api/auth/delete-avatar} with headers {@code X-Idempotency-Key} and {@code X-User-Id: 7650000000001}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK} (empty body); DB {@code avatar_url} set to {@code ""};
     * Redis key {@code peacockxt:user:7650000000001:profile} deleted; MinIO object removed.</p>
     */
    @Test
    void deleteAvatar_existingUserWithUploadedAvatar_clearsDbEvictsCacheAndDeletesMinioObject() throws Exception {
        String avatarKey = "avatars/" + SeedData.USER_MARCUS_ADMIN + "/old.webp";
        putMinioTextObject(PUBLIC_BUCKET, avatarKey, "fake-webp-bytes", "image/webp");
        jdbcTemplate.update("UPDATE `user` SET avatar_url = ? WHERE user_id = ?", avatarKey, SeedData.USER_MARCUS_ADMIN);
        String profileKey = RedisKey.USER_PROFILE.build(SeedData.USER_MARCUS_ADMIN);
        stringRedisTemplate.opsForValue().set(profileKey, "{\"cached\":true}");

        assertThat(minioObjectExists(PUBLIC_BUCKET, avatarKey)).isTrue();

        mockMvc.perform(delete("/api/auth/delete-avatar")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(content().string(""));

        String dbAvatar = jdbcTemplate.queryForObject(
                "SELECT avatar_url FROM `user` WHERE user_id = ?",
                String.class, SeedData.USER_MARCUS_ADMIN
        );
        assertThat(dbAvatar).isEmpty();
        assertThat(stringRedisTemplate.hasKey(profileKey)).isFalse();
        assertThat(minioObjectExists(PUBLIC_BUCKET, avatarKey)).isFalse();
    }

    /**
     * Verifies deleting an avatar for a non-existent user fails with 400 and cleans up the idempotency key.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/auth/delete-avatar} with {@code X-Idempotency-Key}
     * and {@code X-User-Id: 999999999999999}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with JSON
     * {@code {"error": "BUSINESS_RULE_VIOLATION", "message": "User does not exist"}} and idempotency key removed.</p>
     */
    @Test
    void deleteAvatar_nonExistentUser_returns400AndDeletesIdempotencyKey() throws Exception {
        String ik = newIdempotencyKey();
        mockMvc.perform(delete("/api/auth/delete-avatar")
                        .header("X-Idempotency-Key", ik)
                        .header("X-User-Id", SeedData.NON_EXISTENT_USER_ID))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("User does not exist"));

        String redisIk = "IK::" + SeedData.NON_EXISTENT_USER_ID + "::/api/auth/delete-avatar::" + ik;
        assertThat(stringRedisTemplate.hasKey(redisIk)).isFalse();
    }

    /**
     * Verifies {@code @Idempotent} enforcement on {@code DELETE /api/auth/delete-avatar}
     * (missing header rejection and duplicate replay).
     *
     * <p><b>Request / Input:</b>
     * 1) {@code DELETE /api/auth/delete-avatar} missing {@code X-Idempotency-Key};
     * 2) Two consecutive requests with the same {@code X-Idempotency-Key} and {@code X-User-Id: 7650000000002}.</p>
     * <p><b>Expected Output:</b> First returns {@code 400 Bad Request} ({@code "Missing X-Idempotency-Key header"});
     * both duplicate requests return {@code 200 OK} with second replayed from Redis {@code IK::...}.</p>
     */
    @Test
    void deleteAvatar_missingHeaderAndDuplicateReplay_enforcesIdempotency() throws Exception {
        mockMvc.perform(delete("/api/auth/delete-avatar")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("Missing X-Idempotency-Key header"));

        String ik = newIdempotencyKey();
        mockMvc.perform(delete("/api/auth/delete-avatar")
                        .header("X-Idempotency-Key", ik)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk());

        // Second request replays cached status 200 even if we mutate DB back to detect re-execution
        jdbcTemplate.update("UPDATE `user` SET avatar_url = 'avatars/sentinel.webp' WHERE user_id = ?",
                SeedData.USER_SARAH_LEADER_T1);

        mockMvc.perform(delete("/api/auth/delete-avatar")
                        .header("X-Idempotency-Key", ik)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk());

        String sentinel = jdbcTemplate.queryForObject(
                "SELECT avatar_url FROM `user` WHERE user_id = ?",
                String.class, SeedData.USER_SARAH_LEADER_T1
        );
        assertThat(sentinel).isEqualTo("avatars/sentinel.webp");
    }
}