package com.github.peacockxt;

import com.github.peacockxt.infrastructure.constants.RedisKey;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code WsTicketController} ({@code /api/v1/ws-ticket})
 * and real WebSocket handshake verification through {@code WsTicketHandshakeInterceptor}.
 */
class WsTicketControllerTest extends AbstractIntegrationTest {

    private final HttpClient httpClient = HttpClient.newHttpClient();

    private String issueTicket(long userId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/ws-ticket")
                        .header("X-User-Id", userId))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).get("ticket").asText();
    }

    private WebSocket connectWebSocket(String query) {
        URI uri = URI.create("ws://localhost:" + serverPort + "/ws?" + query);
        return httpClient.newWebSocketBuilder()
                .buildAsync(uri, new WebSocket.Listener() {})
                .join();
    }

    private int expectHandshakeRejectionStatus(String query) {
        URI uri = URI.create("ws://localhost:" + serverPort + "/ws?" + query);
        Throwable thrown = null;
        try {
            WebSocket ws = httpClient.newWebSocketBuilder()
                    .buildAsync(uri, new WebSocket.Listener() {})
                    .join();
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "unexpected").join();
        } catch (CompletionException e) {
            thrown = e.getCause();
        }
        assertThat(thrown).isInstanceOf(WebSocketHandshakeException.class);
        return ((WebSocketHandshakeException) thrown).getResponse().statusCode();
    }

    /**
     * Verifies issuing a WebSocket ticket returns a UUID with 30s expiration and stores it in Redis.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/ws-ticket} with header {@code X-User-Id: 7650000000001}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK} with JSON {@code {"ticket": "<uuid>", "expiresInSeconds": 30}};
     * Redis key {@code peacockxt:ws_ticket:{uuid}} equals {@code "7650000000001"} with TTL in {@code (0, 30]}s.</p>
     */
    @Test
    void issueTicket_validSeedUser_returnsUuidAndStores30sTtlInRedis() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/ws-ticket")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticket").isNotEmpty())
                .andExpect(jsonPath("$.expiresInSeconds").value(30))
                .andReturn();

        String ticket = objectMapper.readTree(result.getResponse().getContentAsString()).get("ticket").asText();
        assertThat(UUID.fromString(ticket)).isNotNull();

        String redisKey = RedisKey.WS_TICKET.build(ticket);
        assertThat(stringRedisTemplate.opsForValue().get(redisKey))
                .isEqualTo(String.valueOf(SeedData.USER_MARCUS_ADMIN));
        Long ttl = stringRedisTemplate.getExpire(redisKey, TimeUnit.SECONDS);
        assertThat(ttl).isNotNull().isPositive().isLessThanOrEqualTo(30L);
    }

    /**
     * Verifies missing or non-numeric {@code X-User-Id} header is rejected with HTTP 400.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code POST /api/v1/ws-ticket} without {@code X-User-Id};
     * 2) {@code POST /api/v1/ws-ticket} with {@code X-User-Id: not-a-number}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} for both requests.</p>
     */
    @Test
    void issueTicket_missingOrMalformedHeader_returns400() throws Exception {
        mockMvc.perform(post("/api/v1/ws-ticket"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/ws-ticket")
                        .header("X-User-Id", "not-a-number"))
                .andExpect(status().isBadRequest());
    }

    /**
     * Verifies {@code POST /api/v1/ws-ticket} rejects non-existent, zero, and negative {@code X-User-Id} values
     * with HTTP {@code 400 Bad Request}.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/ws-ticket} with {@code X-User-Id} set to
     * {@code 999999999999999}, {@code -42}, and {@code 0}.</p>
     * <p><b>Expected Output:</b> All three requests return HTTP {@code 400 Bad Request} with
     * {@code error = "BUSINESS_RULE_VIOLATION"} and {@code message = "User does not exist"}.</p>
     */
    @Test
    void issueTicket_nonExistentOrNonPositiveUserId_returns401() throws Exception {
        mockMvc.perform(post("/api/v1/ws-ticket")
                        .header("X-User-Id", SeedData.NON_EXISTENT_USER_ID))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("User does not exist"));

        for (long invalidUserId : new long[]{-42L, 0L}) {
            mockMvc.perform(post("/api/v1/ws-ticket")
                            .header("X-User-Id", invalidUserId))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
                    .andExpect(jsonPath("$.message").value("User authentication is required"));
        }
    }

    /**
     * Verifies end-to-end single-use ticket consumption: an authorized Team 1 member upgrades to WebSocket
     * once and any replay of the same ticket is rejected with 401.
     *
     * <p><b>Request / Input:</b> Issue ticket for Marcus ({@code 7650000000001}), connect to
     * {@code ws://localhost:{port}/ws?ticket={t}&destination=TEAM&targetId=7650000000001}, then retry same URL.</p>
     * <p><b>Expected Output:</b> First upgrade succeeds ({@code 101 Switching Protocols}) and deletes Redis ticket
     * via {@code GETDEL}; second attempt fails with HTTP {@code 401 Unauthorized}.</p>
     */
    @Test
    void wsHandshake_authorizedTeamMemberSucceedsOnceAndReplayIsRejected401() throws Exception {
        String ticket = issueTicket(SeedData.USER_MARCUS_ADMIN);
        String query = "ticket=" + ticket + "&destination=TEAM&targetId=" + SeedData.TEAM_PHOENIX_DEV;

        WebSocket ws = connectWebSocket(query);
        try {
            assertThat(ws.isOutputClosed()).isFalse();
            assertThat(stringRedisTemplate.hasKey(RedisKey.WS_TICKET.build(ticket))).isFalse();
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }

        int replayStatus = expectHandshakeRejectionStatus(query);
        assertThat(replayStatus).isEqualTo(401);
    }

    /**
     * Verifies resource-level authorization rejects non-members across TEAM, CHANNEL, POST, and PRIVATE_SESSION.
     *
     * <p><b>Request / Input:</b> Issue 4 fresh tickets for Sarah ({@code 7650000000002}, not in Team 2 or Session 2)
     * and attempt WS upgrade against Team 2 ({@code 7650000000002}), Team 2 channel ({@code 7650002000008}),
     * Team 2 post ({@code 7650004000006}), and Marcus-Michael session ({@code 7650008000002}).</p>
     * <p><b>Expected Output:</b> All 4 upgrades rejected with HTTP {@code 403 Forbidden}.</p>
     */
    @Test
    void wsHandshake_unauthorizedTargets_rejectedWith403Forbidden() throws Exception {
        String t1 = issueTicket(SeedData.USER_SARAH_LEADER_T1);
        assertThat(expectHandshakeRejectionStatus(
                "ticket=" + t1 + "&destination=TEAM&targetId=" + SeedData.TEAM_PHOENIX_SALES)).isEqualTo(403);

        String t2 = issueTicket(SeedData.USER_SARAH_LEADER_T1);
        assertThat(expectHandshakeRejectionStatus(
                "ticket=" + t2 + "&destination=CHANNEL&targetId=" + SeedData.CHANNEL_T2_SALES_FLOOR)).isEqualTo(403);

        String t3 = issueTicket(SeedData.USER_SARAH_LEADER_T1);
        assertThat(expectHandshakeRejectionStatus(
                "ticket=" + t3 + "&destination=POST&targetId=" + SeedData.POST_T2_SALES)).isEqualTo(403);

        String t4 = issueTicket(SeedData.USER_SARAH_LEADER_T1);
        assertThat(expectHandshakeRejectionStatus(
                "ticket=" + t4 + "&destination=PRIVATE_SESSION&targetId=" + SeedData.SESSION_MARCUS_MICHAEL)).isEqualTo(403);
    }

    /**
     * Verifies fail-fast query validation rejects bad {@code destination} or missing {@code targetId}
     * with HTTP 400 WITHOUT consuming the valid Redis ticket.
     *
     * <p><b>Request / Input:</b> Issue ticket for Marcus, attempt WS upgrade with {@code destination=INVALID}
     * and with {@code destination=TEAM} (no {@code targetId}).</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 400 Bad Request}, and Redis ticket remains intact.</p>
     */
    @Test
    void wsHandshake_malformedQueryParams_failFast400WithoutConsumingTicket() throws Exception {
        String ticket = issueTicket(SeedData.USER_MARCUS_ADMIN);

        assertThat(expectHandshakeRejectionStatus("ticket=" + ticket + "&destination=INVALID&targetId=1"))
                .isEqualTo(400);
        assertThat(expectHandshakeRejectionStatus("ticket=" + ticket + "&destination=TEAM"))
                .isEqualTo(400);
        assertThat(stringRedisTemplate.hasKey(RedisKey.WS_TICKET.build(ticket))).isTrue();
    }

    /**
     * Verifies WebSocket handshakes targeting soft-deleted channels, posts, or teams
     * are rejected with HTTP {@code 403 Forbidden} even for team members.
     *
     * <p><b>Request / Input:</b> Issue tickets for Marcus (Team 1 member) and attempt WS handshakes against
     * deleted channel {@code 7650002000056}, deleted post {@code 7650004000056}, and deleted team
     * {@code 358999327437344768}.</p>
     * <p><b>Expected Output:</b> All three handshakes are rejected with HTTP {@code 403 Forbidden}.</p>
     */
    @Test
    void wsHandshake_deletedChannelPostOrTeam_rejectedWith403Forbidden() throws Exception {
        String tChannel = issueTicket(SeedData.USER_MARCUS_ADMIN);
        assertThat(expectHandshakeRejectionStatus(
                "ticket=" + tChannel + "&destination=CHANNEL&targetId=" + SeedData.CHANNEL_T1_DELETED))
                .isEqualTo(403);

        String tPost = issueTicket(SeedData.USER_MARCUS_ADMIN);
        assertThat(expectHandshakeRejectionStatus(
                "ticket=" + tPost + "&destination=POST&targetId=" + SeedData.POST_T1_DELETED))
                .isEqualTo(403);

        String tTeam = issueTicket(SeedData.USER_MARCUS_ADMIN);
        assertThat(expectHandshakeRejectionStatus(
                "ticket=" + tTeam + "&destination=TEAM&targetId=" + SeedData.TEAM_DELETED_MASTER))
                .isEqualTo(403);
    }

    /**
     * Verifies {@code destination=USER} allows valid users while rejecting non-existent users
     * at both ticket issuance ({@code 400}) and handshake defense-in-depth ({@code 403}).
     *
     * <p><b>Request / Input:</b>
     * 1) Issue ticket for Marcus and connect to {@code ws://localhost:{port}/ws?ticket={t}&destination=USER};
     * 2) Request {@code POST /api/v1/ws-ticket} with {@code X-User-Id: 999999999999999};
     * 3) Seed a forged Redis ticket mapped to {@code 999999999999999} and attempt WS upgrade with {@code destination=USER}.</p>
     * <p><b>Expected Output:</b>
     * 1) Valid user upgrades cleanly ({@code 101 Switching Protocols});
     * 2) Non-existent user ticket request returns HTTP {@code 400 Bad Request} ({@code BUSINESS_RULE_VIOLATION});
     * 3) Forged Redis ticket handshake is rejected with HTTP {@code 403 Forbidden}.</p>
     */
    @Test
    void wsHandshake_userDestination_allowsValidUserAndRejectsNonExistentUser() throws Exception {
        // 1) Valid user still connects cleanly to destination=USER
        String validTicket = issueTicket(SeedData.USER_MARCUS_ADMIN);
        WebSocket ws = connectWebSocket("ticket=" + validTicket + "&destination=USER");
        try {
            assertThat(ws.isOutputClosed()).isFalse();
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }

        // 2) Non-existent user blocked at ticket issuance with 401 UNAUTHORIZED
        mockMvc.perform(post("/api/v1/ws-ticket")
                        .header("X-User-Id", SeedData.NON_EXISTENT_USER_ID))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));

        // 3) Defense-in-depth: even if a stale/forged Redis ticket exists for a non-existent user, handshake rejects 403
        String forgedTicket = UUID.randomUUID().toString();
        stringRedisTemplate.opsForValue().set(
                RedisKey.WS_TICKET.build(forgedTicket),
                String.valueOf(SeedData.NON_EXISTENT_USER_ID),
                RedisKey.WS_TICKET.getTtl()
        );
        assertThat(expectHandshakeRejectionStatus("ticket=" + forgedTicket + "&destination=USER"))
                .isEqualTo(403);
    }

    /**
     * Verifies a user with a {@code PENDING} membership is strictly rejected with HTTP 403 on WebSocket
     * handshakes targeting that team, its channels, and its posts until approved.
     */
    @Test
    void wsHandshake_pendingMember_rejectedWith403UntilApproved() throws Exception {
        // Sarah joins PRIVATE Team 3 -> PENDING
        MvcResult joinRes = mockMvc.perform(post("/api/v1/teams/{teamId}/memberships/join", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andReturn();
        long membershipId = objectMapper.readTree(joinRes.getResponse().getContentAsString())
                .get("membershipId").asLong();

        Long t3ChannelId = jdbcTemplate.queryForObject(
                "SELECT channel_id FROM `channel` WHERE team_id = ? AND status != 'DELETED' LIMIT 1",
                Long.class, SeedData.TEAM_PHOENIX_DESIGN);
        Long t3PostId = jdbcTemplate.queryForObject(
                "SELECT post_id FROM `post` WHERE team_id = ? AND status != 'DELETED' LIMIT 1",
                Long.class, SeedData.TEAM_PHOENIX_DESIGN);

        // PENDING member rejected on TEAM, CHANNEL, and POST WS handshakes
        assertThat(expectHandshakeRejectionStatus(
                "ticket=" + issueTicket(SeedData.USER_SARAH_LEADER_T1) + "&destination=TEAM&targetId=" + SeedData.TEAM_PHOENIX_DESIGN))
                .isEqualTo(403);
        assertThat(expectHandshakeRejectionStatus(
                "ticket=" + issueTicket(SeedData.USER_SARAH_LEADER_T1) + "&destination=CHANNEL&targetId=" + t3ChannelId))
                .isEqualTo(403);
        assertThat(expectHandshakeRejectionStatus(
                "ticket=" + issueTicket(SeedData.USER_SARAH_LEADER_T1) + "&destination=POST&targetId=" + t3PostId))
                .isEqualTo(403);

        // Marcus (Team 3 ADMIN) approves Sarah -> ACTIVE
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                        "/api/v1/teams/{teamId}/memberships/{membershipId}/approve",
                        SeedData.TEAM_PHOENIX_DESIGN, membershipId)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        // Now Sarah connects to TEAM 3 cleanly
        WebSocket ws = connectWebSocket(
                "ticket=" + issueTicket(SeedData.USER_SARAH_LEADER_T1) + "&destination=TEAM&targetId=" + SeedData.TEAM_PHOENIX_DESIGN);
        try {
            assertThat(ws.isOutputClosed()).isFalse();
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }
}