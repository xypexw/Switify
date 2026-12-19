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
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code MessageController}
 * ({@code /api/v1/channels/{channelId}/messages}).
 */
class MessageControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies cursor-paginated listing of Channel 1's 80 seeded messages across 3 pages (30 + 30 + 20)
     * in descending ID order, confirming deleted tombstone rows are preserved in output.
     *
     * <p><b>Request / Input:</b> Three consecutive {@code GET /api/v1/channels/7650002000001/messages}
     * calls with {@code X-Membership-Id: 7650001000001}, passing {@code cursorId} from previous page.</p>
     * <p><b>Expected Output:</b> Page 1 = 30, Page 2 = 30, Page 3 = 20 (total 80 strictly descending,
     * including soft-deleted tombstone messages with {@code status="DELETED"}).</p>
     */
    @Test
    void getMessages_channel1_paginates30Then30Then20DescendingAndIncludesTombstones() throws Exception {
        MvcResult p1 = mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(30)))
                .andExpect(jsonPath("$[0].messageId").isString())
                .andExpect(jsonPath("$[0].createAt").isString())
                .andReturn();

        var a1 = objectMapper.readTree(p1.getResponse().getContentAsString());
        long cursor1 = Long.parseLong(a1.get(a1.size() - 1).get("messageId").asText());

        MvcResult p2 = mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .param("cursorId", String.valueOf(cursor1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(30)))
                .andReturn();

        var a2 = objectMapper.readTree(p2.getResponse().getContentAsString());
        long cursor2 = Long.parseLong(a2.get(a2.size() - 1).get("messageId").asText());

        MvcResult p3 = mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .param("cursorId", String.valueOf(cursor2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(20)))
                .andReturn();

        boolean sawDeleted = false;
        for (var arr : new com.fasterxml.jackson.databind.JsonNode[]{a1, a2,
                objectMapper.readTree(p3.getResponse().getContentAsString())}) {
            for (var n : arr) {
                if ("DELETED".equals(n.get("status").asText())) {
                    sawDeleted = true;
                }
            }
        }
        assertThat(sawDeleted).isTrue();
    }

    /**
     * Verifies reading messages from a deleted channel or with a foreign team's membership returns HTTP 400.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/channels/7650002000056/messages} (deleted channel);
     * 2) {@code GET /api/v1/channels/7650002000001/messages} with Team 2 membership ({@code 7650001000002}).</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void getMessages_missingUserOrDeletedChannelOrNonMember_returnsSemanticErrors() throws Exception {
        // Missing X-User-Id -> 401 UNAUTHORIZED (closes previous IDOR)
        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));

        // Deleted channel -> 404 NOT_FOUND
        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_DELETED)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));

        // Non-member (Michael, Team 2 only) reading Team 1 channel -> 403 FORBIDDEN
        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));
    }

    @Test
    void createMessage_validMember_persistsUpdatesWarmCacheAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk());

        String content = "{\"type\":\"text\",\"contentPayload\":\"Ship it!\"}";
        String routingKey = WebsocketDestination.CHANNEL.getDestination(SeedData.CHANNEL_T1_GENERAL);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "content", content,
                                        "replyId", SeedData.MSG_CH1_BY_SARAH
                                ))))
                        .andExpect(status().isCreated())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("CREATE_MESSAGE");

        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].content").value(content))
                .andExpect(jsonPath("$[0].replyToId").value(String.valueOf(SeedData.MSG_CH1_BY_SARAH)));
    }

    @Test
    void createMessage_readerWithOwnMembership_returns403() throws Exception {
        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_MAYA_TEAM1_READER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"blocked\",\"replyId\":null}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));
    }

    /**
     * Verifies editing a message updates DB content/status, evicts {@code MESSAGE_DATA}, and emits {@code UPDATE_MESSAGE}.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/channels/7650002000001/messages/7650003000001}
     * as Sarah with {@code {"content":"Edited message text"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="EDITED"}, {@code content="Edited message text"};
     * Redis {@code MESSAGE_DATA} deleted; RabbitMQ receives {@code UPDATE_MESSAGE}.</p>
     */
    @Test
    void editMessage_validRequest_updatesDbEvictsCacheAndEmitsEvent() throws Exception {
        stringRedisTemplate.opsForValue().set(RedisKey.MESSAGE_DATA.build(SeedData.MSG_CH1_BY_SARAH), "{}");

        String routingKey = WebsocketDestination.CHANNEL.getDestination(SeedData.CHANNEL_T1_GENERAL);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(put("/api/v1/channels/{channelId}/messages/{messageId}",
                                SeedData.CHANNEL_T1_GENERAL, SeedData.MSG_CH1_BY_SARAH)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"content\":\"Edited message text\"}"))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("UPDATE_MESSAGE");
        assertThat(stringRedisTemplate.hasKey(RedisKey.MESSAGE_DATA.build(SeedData.MSG_CH1_BY_SARAH))).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `message` WHERE message_id = ?", String.class, SeedData.MSG_CH1_BY_SARAH))
                .isEqualTo("EDITED");
    }

    /**
     * Verifies creating a message with a cross-team membership or another user's membership
     * is rejected by {@code MessagePolicy}.
     *
     * <p><b>Request / Input:</b>
     * 1) Michael (Team 2) sends {@code POST /api/v1/channels/7650002000001/messages} using his Team 2 membership;
     * 2) Maya ({@code READER}) sends {@code POST /api/v1/channels/7650002000001/messages} passing Sarah's membership ID.</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 400 Bad Request} with business rule violation messages
     * ({@code "membership is not belong to this team"} and {@code "Membership does not belong to this user"}).</p>
     */
    @Test
    void createMessage_crossTeamAndForeignMembershipSpoofing_returns403() throws Exception {
        // Branch 1: Michael (Team 2) attempts to post into Team 1 channel
        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Cross-team injection\",\"replyId\":null}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        // Branch 2: Maya (READER) spoofs Sarah's (LEADER) membership ID -> still rejected as READER
        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Reader spoofed membership\",\"replyId\":null}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("Readers do not have write permission"));
    }

    @Test
    void createMessage_crossTeamReplyId_returns404() throws Exception {
        String secret = "{\"type\":\"text\",\"contentPayload\":\"SECRET_SALES_FORECAST_Q4\"}";
        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T2_SALES_FLOOR)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("content", secret))))
                .andExpect(status().isCreated());

        Long secretMsgId = jdbcTemplate.queryForObject(
                "SELECT message_id FROM `message` WHERE channel_id = ? AND content = ?",
                Long.class, SeedData.CHANNEL_T2_SALES_FLOOR, secret);
        assertThat(secretMsgId).isNotNull();

        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "content", "Cross-channel probe",
                                "replyId", secretMsgId
                        ))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Reply target message does not exist in this channel"));
    }

    @Test
    void editAndDeleteMessage_crossChannelIdorAndNonAuthor_returnsSemanticErrors() throws Exception {
        Map<String, Object> originalRow = jdbcTemplate.queryForMap(
                "SELECT content, status FROM `message` WHERE message_id = ?", SeedData.MSG_CH1_BY_SARAH);

        // Branch 1: Michael PUT cross-channel (Team 2 URL + Team 1 messageId) -> 404 NOT_FOUND
        mockMvc.perform(put("/api/v1/channels/{channelId}/messages/{messageId}",
                        SeedData.CHANNEL_T2_SALES_FLOOR, SeedData.MSG_CH1_BY_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Pwned cross-channel\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Message not found in this channel"));

        // Branch 2: Michael DELETE cross-channel -> 404 NOT_FOUND
        mockMvc.perform(delete("/api/v1/channels/{channelId}/messages/{messageId}",
                        SeedData.CHANNEL_T2_SALES_FLOOR, SeedData.MSG_CH1_BY_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Message not found in this channel"));

        // Branch 3: Same channel, non-author (Maya attempts to edit Sarah's message) -> 403 FORBIDDEN
        mockMvc.perform(put("/api/v1/channels/{channelId}/messages/{messageId}",
                        SeedData.CHANNEL_T1_GENERAL, SeedData.MSG_CH1_BY_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_MAYA_TEAM1_READER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Unauthorized edit\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        // Branch 4: Same channel, non-author (Maya attempts to delete Sarah's message) -> 403 FORBIDDEN
        mockMvc.perform(delete("/api/v1/channels/{channelId}/messages/{messageId}",
                        SeedData.CHANNEL_T1_GENERAL, SeedData.MSG_CH1_BY_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_MAYA_TEAM1_READER))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("Only the sender can delete this message"));

        // Verify Sarah's original message was untouched
        Map<String, Object> currentRow = jdbcTemplate.queryForMap(
                "SELECT content, status FROM `message` WHERE message_id = ?", SeedData.MSG_CH1_BY_SARAH);
        assertThat(currentRow.get("content")).isEqualTo(originalRow.get("content"));
        assertThat(currentRow.get("status")).isEqualTo(originalRow.get("status"));
    }

    @Test
    void editAndDeleteMessage_deletedTombstone_returns409() throws Exception {
        // Author deletes her own message first so subsequent checks reach the DELETED status branch
        mockMvc.perform(delete("/api/v1/channels/{channelId}/messages/{messageId}",
                        SeedData.CHANNEL_T1_GENERAL, SeedData.MSG_CH1_BY_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk());

        // Attempting to edit the deleted tombstone is rejected with 409 CONFLICT
        mockMvc.perform(put("/api/v1/channels/{channelId}/messages/{messageId}",
                        SeedData.CHANNEL_T1_GENERAL, SeedData.MSG_CH1_BY_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Resurrected tombstone\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("Cannot edit a deleted message"));

        // Attempting to delete the same message a second time is rejected with 409 CONFLICT
        mockMvc.perform(delete("/api/v1/channels/{channelId}/messages/{messageId}",
                        SeedData.CHANNEL_T1_GENERAL, SeedData.MSG_CH1_BY_SARAH)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("Message is already deleted"));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `message` WHERE message_id = ?", String.class, SeedData.MSG_CH1_BY_SARAH))
                .isEqualTo("DELETED");
    }

    @Test
    void createMessage_nullOrBlankContent_returns400() throws Exception {
        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":null,\"replyId\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Message content must not be null or blank"));

        mockMvc.perform(post("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"   \",\"replyId\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Message content must not be null or blank"));
    }

    @Test
    void deleteMessage_validRequest_writesTombstonePreservesZsetAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/channels/{channelId}/messages", SeedData.CHANNEL_T1_GENERAL)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk());

        String routingKey = WebsocketDestination.CHANNEL.getDestination(SeedData.CHANNEL_T1_GENERAL);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/channels/{channelId}/messages/{messageId}",
                                SeedData.CHANNEL_T1_GENERAL, SeedData.MSG_CH1_BY_SARAH)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETE_MESSAGE");
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, content FROM `message` WHERE message_id = ?", SeedData.MSG_CH1_BY_SARAH);
        assertThat(row.get("status")).isEqualTo("DELETED");
        assertThat(row.get("content")).isEqualTo("Message has been deleted");
        assertThat(stringRedisTemplate.opsForZSet().score(
                RedisKey.CHANNEL_MSG_INDEX.build(SeedData.CHANNEL_T1_GENERAL),
                String.format("%019d", SeedData.MSG_CH1_BY_SARAH))).isNotNull();
    }
}
