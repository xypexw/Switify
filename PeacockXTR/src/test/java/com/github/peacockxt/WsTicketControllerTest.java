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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
     * [BUG REPRO] Demonstrates {@code WsTicketController} never validates user existence or positive IDs,
     * issuing valid Redis tickets for non-existent and negative {@code X-User-Id} values.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/ws-ticket} with {@code X-User-Id: 999999999999999}
     * and {@code X-User-Id: -42}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 400 Bad Request} rejecting unknown/invalid user IDs.</p>
     * <p><b>Actual Output (BUG):</b> HTTP {@code 200 OK} returning valid tickets persisted in Redis.</p>
     */
    @Test
    void bug_issueTicket_nonExistentOrNegativeUserId_stillIssuesTicket() throws Exception {
        String fakeUserTicket = issueTicket(SeedData.NON_EXISTENT_USER_ID);
        String negativeUserTicket = issueTicket(-42L);

        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.WS_TICKET.build(fakeUserTicket)))
                .isEqualTo(String.valueOf(SeedData.NON_EXISTENT_USER_ID));
        assertThat(stringRedisTemplate.opsForValue().get(RedisKey.WS_TICKET.build(negativeUserTicket)))
                .isEqualTo("-42");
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
     * [BUG REPRO] Demonstrates {@code WebSocketSecurityService} does not check {@code status != 'DELETED'}
     * on channels or posts, allowing team members to open WebSocket subscriptions to deleted resources.
     *
     * <p><b>Request / Input:</b> Issue tickets for Marcus (Team 1 member) and connect to deleted channel
     * {@code 7650002000056} and deleted post {@code 7650004000056}.</p>
     * <p><b>Expected Output (Correct Spec):</b> HTTP {@code 403 Forbidden} or {@code 404 Not Found}.</p>
     * <p><b>Actual Output (BUG):</b> Both handshakes succeed ({@code 101 Switching Protocols}).</p>
     */
    @Test
    void bug_wsHandshake_deletedChannelAndDeletedPost_stillAcceptedForMember() throws Exception {
        String tChannel = issueTicket(SeedData.USER_MARCUS_ADMIN);
        WebSocket wsChannel = connectWebSocket(
                "ticket=" + tChannel + "&destination=CHANNEL&targetId=" + SeedData.CHANNEL_T1_DELETED);
        try {
            assertThat(wsChannel.isOutputClosed()).isFalse();
        } finally {
            wsChannel.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }

        String tPost = issueTicket(SeedData.USER_MARCUS_ADMIN);
        WebSocket wsPost = connectWebSocket(
                "ticket=" + tPost + "&destination=POST&targetId=" + SeedData.POST_T1_DELETED);
        try {
            assertThat(wsPost.isOutputClosed()).isFalse();
        } finally {
            wsPost.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }

    /**
     * [BUG REPRO] Demonstrates that combining unvalidated ticket issuance with unconditional
     * {@code destination=USER} authorization allows a non-existent userId to establish a WebSocket session.
     *
     * <p><b>Request / Input:</b> Issue ticket for {@code X-User-Id: 999999999999999} and connect to
     * {@code ws://localhost:{port}/ws?ticket={t}&destination=USER}.</p>
     * <p><b>Expected Output (Correct Spec):</b> Rejected at ticket issuance or handshake.</p>
     * <p><b>Actual Output (BUG):</b> Handshake succeeds ({@code 101 Switching Protocols}).</p>
     */
    @Test
    void bug_wsHandshake_nonExistentUserOnUserDestination_succeeds() throws Exception {
        String ticket = issueTicket(SeedData.NON_EXISTENT_USER_ID);
        WebSocket ws = connectWebSocket("ticket=" + ticket + "&destination=USER");
        try {
            assertThat(ws.isOutputClosed()).isFalse();
        } finally {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
        }
    }
}
