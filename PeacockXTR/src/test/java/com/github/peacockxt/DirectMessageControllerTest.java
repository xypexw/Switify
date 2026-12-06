package com.github.peacockxt;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code DirectMessageController}
 * ({@code /api/v1/private-sessions/{sessionId}/messages}).
 */
class DirectMessageControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies cursor-paginated listing of Session 1's 68 seeded DMs (50 + 18 descending),
     * including deleted tombstone rows, with populated {@code createAt} timestamps.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/private-sessions/7650008000001/messages} with {@code X-User-Id: 7650000000001};
     * 2) {@code GET /api/v1/private-sessions/7650008000001/messages?cursorId={lastIdFromPage1}}.</p>
     * <p><b>Expected Output:</b> Page 1 returns {@code 200 OK} with 50 items strictly descending and non-null {@code createAt};
     * Page 2 returns 18 items (tombstone included).</p>
     */
    @Test
    void getDirectMessages_session1_paginates50Then18AndPopulatesCreateAt() throws Exception {
        MvcResult p1 = mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages",
                        SeedData.SESSION_MARCUS_SARAH)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(50)))
                .andExpect(jsonPath("$[0].messageId").isString())
                .andExpect(jsonPath("$[0].createAt").value(notNullValue()))
                .andReturn();

        var a1 = objectMapper.readTree(p1.getResponse().getContentAsString());
        long prev = Long.MAX_VALUE;
        for (var n : a1) {
            long id = Long.parseLong(n.get("messageId").asText());
            assertThat(id).isLessThan(prev);
            assertThat(n.get("createAt").isNull()).isFalse();
            prev = id;
        }

        mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("cursorId", String.valueOf(prev)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(18)));
    }

    /**
     * Verifies non-participants and unknown sessions are rejected on {@code GET} with HTTP 400.
     *
     * <p><b>Request / Input:</b>
     * 1) James ({@code 7650000000003}) reading Marcus-Sarah session ({@code 7650008000001});
     * 2) Marcus reading non-existent session ({@code 999999999999991}).</p>
     * <p><b>Expected Output:</b>
     * 1) {@code 400 Bad Request} ({@code "User does not belong to this session"});
     * 2) {@code 400 Bad Request} ({@code "Session Not Found"}).</p>
     */
    @Test
    void getDirectMessages_nonParticipantOrUnknownSession_returns400() throws Exception {
        mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("User does not belong to this session"));

        mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages", SeedData.NON_EXISTENT_SESSION_ID)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Session Not Found"));
    }

    /**
     * Verifies sending a DM persists to MySQL, updates warm Redis ZSET, and publishes {@code CREATE_PRIVATE_MESSAGE}.
     *
     * <p><b>Request / Input:</b> Warm Session 1 ZSET, then send
     * {@code POST /api/v1/private-sessions/7650008000001/messages} as Marcus with JSON
     * {@code {"content":"{\"type\":\"text\",\"contentPayload\":\"Ping Sarah\"}","replyToId":7650009000002}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 201 Created}; RabbitMQ topic {@code /topic/session.7650008000001}
     * receives {@code CREATE_PRIVATE_MESSAGE}; subsequent GET shows the new DM at index 0 with reply metadata.</p>
     */
    @Test
    void createDirectMessage_validParticipant_persistsUpdatesWarmCacheAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk());

        String content = "{\"type\":\"text\",\"contentPayload\":\"Ping Sarah\"}";
        String routingKey = WebsocketDestination.PRIVATE_SESSION.getDestination(SeedData.SESSION_MARCUS_SARAH);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(post("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "content", content,
                                        "replyToId", SeedData.DM_S1_BY_SARAH
                                ))))
                        .andExpect(status().isCreated())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("CREATE_PRIVATE_MESSAGE");

        mockMvc.perform(get("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].content").value(content))
                .andExpect(jsonPath("$[0].replyToId").value(String.valueOf(SeedData.DM_S1_BY_SARAH)));
    }

    /**
     * Verifies a non-participant cannot inject direct messages into another pair's private session.
     *
     * <p><b>Request / Input:</b> Michael ({@code 7650000000007}, NOT a participant in Marcus-Sarah session)
     * sends {@code POST /api/v1/private-sessions/7650008000001/messages}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"};
     * no DM from Michael is persisted in Marcus-Sarah's session.</p>
     */
    @Test
    void createDirectMessage_nonParticipant_returns400AndDoesNotPersist() throws Exception {
        mockMvc.perform(post("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Intruder message\",\"replyToId\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `direct_message` WHERE session_id = ? AND sender_id = ?",
                Integer.class, SeedData.SESSION_MARCUS_SARAH, SeedData.USER_MICHAEL_LEADER_T2);
        assertThat(count).isZero();
    }

    /**
     * Verifies cross-session {@code replyToId} is rejected with HTTP 400 and never persisted or leaked.
     *
     * <p><b>Request / Input:</b> Sarah sends {@code POST /api/v1/private-sessions/7650008000001/messages}
     * with {@code replyToId = 7650009000004} (DM belonging to Session 2).</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"};
     * no DM referencing {@code 7650009000004} is persisted in Session 1.</p>
     */
    @Test
    void createDirectMessage_crossSessionReplyToId_returns400AndDoesNotLeakForeignMessage() throws Exception {
        mockMvc.perform(post("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "content", "Sniffing other session DM",
                                "replyToId", SeedData.DM_S2_BY_MARCUS
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        Integer leakedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `direct_message` WHERE session_id = ? AND reply_to_id = ?",
                Integer.class, SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S2_BY_MARCUS);
        assertThat(leakedCount).isZero();
    }

    /**
     * Verifies sender can update their DM, evicting {@code DIRECT_MESSAGE_DATA} and emitting {@code UPDATE_PRIVATE_MESSAGE}.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/private-sessions/7650008000001/messages/7650009000001}
     * as Marcus with {@code {"content":"Updated DM"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="EDITED"}; {@code DIRECT_MESSAGE_DATA} deleted;
     * RabbitMQ receives {@code UPDATE_PRIVATE_MESSAGE}.</p>
     */
    @Test
    void updateDirectMessage_bySender_updatesDbEvictsCacheAndEmitsEvent() throws Exception {
        stringRedisTemplate.opsForValue().set(RedisKey.DIRECT_MESSAGE_DATA.build(SeedData.DM_S1_BY_MARCUS), "{}");

        String routingKey = WebsocketDestination.PRIVATE_SESSION.getDestination(SeedData.SESSION_MARCUS_SARAH);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(put("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                                SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S1_BY_MARCUS)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"content\":\"Updated DM\"}"))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("UPDATE_PRIVATE_MESSAGE");
        assertThat(stringRedisTemplate.hasKey(RedisKey.DIRECT_MESSAGE_DATA.build(SeedData.DM_S1_BY_MARCUS))).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S1_BY_MARCUS))
                .isEqualTo("EDITED");
    }

    /**
     * Verifies neither the conversation partner nor a cross-session caller can edit or delete
     * another user's or another session's DM.
     *
     * <p><b>Request / Input:</b>
     * 1) Sarah calls {@code PUT} on Marcus's DM {@code 7650009000001} in Session 1;
     * 2) Sarah calls {@code PUT /api/v1/private-sessions/7650008000001/messages/7650009000004} (Session 2 DM);
     * 3) Sarah calls {@code DELETE} on Marcus's DM {@code 7650009000001} in Session 1;
     * 4) Sarah calls {@code DELETE /api/v1/private-sessions/7650008000001/messages/7650009000004} (Session 2 DM).</p>
     * <p><b>Expected Output:</b> All 4 requests return HTTP {@code 400 Bad Request} with
     * {@code error = "BUSINESS_RULE_VIOLATION"}; both Session 1 and Session 2 DMs remain unchanged and not {@code DELETED}.</p>
     */
    @Test
    void updateAndDeleteDirectMessage_partnerOrCrossSession_returns400AndLeavesMessagesUnchanged() throws Exception {
        String s1OriginalContent = jdbcTemplate.queryForObject(
                "SELECT content FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S1_BY_MARCUS);
        String s2OriginalContent = jdbcTemplate.queryForObject(
                "SELECT content FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S2_BY_MARCUS);

        // 1) Partner attempts to edit sender's DM in the same session
        mockMvc.perform(put("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                        SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S1_BY_MARCUS)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Partner overwrote sender DM\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        // 2) Cross-session PUT using Session 1 path on Session 2's DM
        mockMvc.perform(put("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                        SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S2_BY_MARCUS)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Cross-session DM hijack\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        // 3) Partner attempts to delete sender's DM in the same session
        mockMvc.perform(delete("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                        SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S1_BY_MARCUS)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        // 4) Cross-session DELETE using Session 1 path on Session 2's DM
        mockMvc.perform(delete("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                        SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S2_BY_MARCUS)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT content FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S1_BY_MARCUS))
                .isEqualTo(s1OriginalContent);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S1_BY_MARCUS))
                .isNotEqualTo("DELETED");

        assertThat(jdbcTemplate.queryForObject(
                "SELECT content FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S2_BY_MARCUS))
                .isEqualTo(s2OriginalContent);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S2_BY_MARCUS))
                .isNotEqualTo("DELETED");
    }

    /**
     * Verifies {@code PUT} on a soft-deleted DM is rejected with HTTP 400 and does not resurrect the tombstone.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/private-sessions/7650008000001/messages/7650009000079}
     * (already {@code DELETED} in {@code Database.sql}) by Marcus.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"};
     * DB {@code status} remains {@code DELETED}.</p>
     */
    @Test
    void updateDirectMessage_deletedTombstone_returns400AndRemainsDeleted() throws Exception {
        mockMvc.perform(put("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                        SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S1_DELETED)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Resurrected DM\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `direct_message` WHERE message_id = ?", String.class, SeedData.DM_S1_DELETED))
                .isEqualTo("DELETED");
    }

    /**
     * Verifies deleting a DM writes tombstone content and emits past-tense {@code DELETED_PRIVATE_MESSAGE} event.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/private-sessions/7650008000001/messages/7650009000001} as Marcus.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="DELETED"},
     * {@code content="Message have been deleted"}; RabbitMQ receives {@code DELETED_PRIVATE_MESSAGE}.</p>
     */
    @Test
    void deleteDirectMessage_validParticipant_writesTombstoneAndEmitsDeletedPrivateMessageEvent() throws Exception {
        String routingKey = WebsocketDestination.PRIVATE_SESSION.getDestination(SeedData.SESSION_MARCUS_SARAH);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/private-sessions/{sessionId}/messages/{messageId}",
                                SeedData.SESSION_MARCUS_SARAH, SeedData.DM_S1_BY_MARCUS)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETED_PRIVATE_MESSAGE");
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, content FROM `direct_message` WHERE message_id = ?", SeedData.DM_S1_BY_MARCUS);
        assertThat(row.get("status")).isEqualTo("DELETED");
        assertThat(row.get("content")).isEqualTo("Message have been deleted");
    }

    /**
     * Verifies null or blank {@code content} on DM creation is rejected with HTTP 400 without persisting.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code POST /api/v1/private-sessions/7650008000001/messages} with {@code {"content":null,"replyToId":null}};
     * 2) {@code POST /api/v1/private-sessions/7650008000001/messages} with {@code {"content":"   ","replyToId":null}}.</p>
     * <p><b>Expected Output:</b> Both requests return HTTP {@code 400 Bad Request} with
     * {@code error = "BUSINESS_RULE_VIOLATION"}; no row with {@code content IS NULL} is persisted.</p>
     */
    @Test
    void createDirectMessage_nullOrBlankContent_returns400AndDoesNotPersist() throws Exception {
        mockMvc.perform(post("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":null,\"replyToId\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        mockMvc.perform(post("/api/v1/private-sessions/{sessionId}/messages", SeedData.SESSION_MARCUS_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"   \",\"replyToId\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        Integer nullCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `direct_message` WHERE session_id = ? AND content IS NULL",
                Integer.class, SeedData.SESSION_MARCUS_SARAH);
        assertThat(nullCount).isZero();
    }
}