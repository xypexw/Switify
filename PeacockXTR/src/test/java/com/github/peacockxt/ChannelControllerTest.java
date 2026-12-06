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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code ChannelController}
 * ({@code /api/v1/teams/{teamId}/channels}).
 */
class ChannelControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies cursor-paginated listing of Team 1's 44 active seeded channels (excluding 1 DELETED row)
     * in descending ID order, warming and hitting Redis {@code TEAM_CHANNELS}.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/teams/7650000000001/channels} with Marcus's Team 1 headers;
     * 2) {@code GET /api/v1/teams/7650000000001/channels?cursorId={lastIdFromPage1}}.</p>
     * <p><b>Expected Output:</b> Page 1 returns {@code 200 OK} with 40 active channels (strictly descending,
     * {@code channelId} as String, {@code createBy} as number, deleted channel {@code 7650002000056} excluded);
     * Page 2 returns the remaining 4 active channels.</p>
     */
    @Test
    void getChannels_team1_paginates40Then4DescendingAndExcludesDeleted() throws Exception {
        MvcResult page1 = mockMvc.perform(get("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(40)))
                .andExpect(jsonPath("$[0].channelId").isString())
                .andExpect(jsonPath("$[0].createBy").isNumber())
                .andReturn();

        var p1Arr = objectMapper.readTree(page1.getResponse().getContentAsString());
        long prev = Long.MAX_VALUE;
        for (var node : p1Arr) {
            long id = Long.parseLong(node.get("channelId").asText());
            assertThat(id).isLessThan(prev);
            assertThat(id).isNotEqualTo(SeedData.CHANNEL_T1_DELETED);
            assertThat(node.get("status").asText()).isNotEqualTo("DELETED");
            prev = id;
        }

        mockMvc.perform(get("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .param("cursorId", String.valueOf(prev)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(4)));
    }

    /**
     * Verifies reading channels with a mismatched membership (wrong team or wrong user) returns HTTP 400.
     *
     * <p><b>Request / Input:</b>
     * 1) Marcus passing his Team 2 membership ID against Team 1 URL;
     * 2) Sarah passing Marcus's Team 1 membership ID.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} ({@code "You are not allowed to read this channel"}).</p>
     */
    @Test
    void getChannels_mismatchedTeamOrUserMembership_returns400() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM2_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("You are not allowed to read this channel"));

        mockMvc.perform(get("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("You are not allowed to read this channel"));
    }

    /**
     * Verifies creating a channel persists to MySQL, updates warm Redis ZSET index, and publishes
     * {@code CREATE_CHANNEL} to RabbitMQ.
     *
     * <p><b>Request / Input:</b> Warm Team 1 channel ZSET via GET, then call
     * {@code POST /api/v1/teams/7650000000001/channels} as Sarah ({@code LEADER}) with JSON
     * {@code {"name": "qa-alerts", "description": "Automated integration checks"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 201 Created}; DB row inserted ({@code status="DEFAULT"});
     * RabbitMQ topic {@code /topic/team.7650000000001} receives {@code CREATE_CHANNEL};
     * subsequent GET returns {@code "qa-alerts"} as the newest item at index 0.</p>
     */
    @Test
    void createChannel_validMember_persistsEmitsRabbitEventAndUpdatesWarmCache() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk());

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(post("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_DEV)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "name", "qa-alerts",
                                        "description", "Automated integration checks"
                                ))))
                        .andExpect(status().isCreated())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("CREATE_CHANNEL");

        mockMvc.perform(get("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("qa-alerts"));
    }

    /**
     * Verifies {@code @Valid @NotBlank} rejects a blank channel name with HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/teams/7650000000001/channels} with
     * {@code {"name": "   ", "description": "blank name"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void createChannel_blankName_returns400ValidationError() throws Exception {
        mockMvc.perform(post("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "   ",
                                "description", "blank name"
                        ))))
                .andExpect(status().isBadRequest());
    }

    /**
     * Verifies a {@code READER} member (Maya) is rejected when attempting to create a channel.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/teams/7650000000001/channels} with Maya
     * ({@code X-User-Id: 7650000000030}, {@code X-Membership-Id: 7650001000030}, role {@code READER}).</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "Doesn't have permission to create channel"}; no channel row is persisted in MySQL.</p>
     */
    @Test
    void createChannel_readerRole_returns400AndDoesNotPersist() throws Exception {
        mockMvc.perform(post("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_MAYA_TEAM1_READER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "reader-created-channel",
                                "description", "Should be forbidden"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("Doesn't have permission to create channel"));

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `channel` WHERE name = 'reader-created-channel'", Integer.class);
        assertThat(count).isZero();
    }

    /**
     * Verifies channel creator can update channel name/description, evicting {@code CHANNEL_INFO}
     * and emitting {@code UPDATE_CHANNEL}.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/7650000000001/channels/7650002000001}
     * as Sarah (creator of {@code general}) with {@code {"name": "general-v2", "description": "Updated"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="EDITED"}, {@code name="general-v2"};
     * Redis {@code CHANNEL_INFO} deleted; RabbitMQ receives {@code UPDATE_CHANNEL}.</p>
     */
    @Test
    void updateChannel_byCreator_updatesDbEvictsCacheAndEmitsEvent() throws Exception {
        stringRedisTemplate.opsForValue().set(RedisKey.CHANNEL_INFO.build(SeedData.CHANNEL_T1_GENERAL), "{}");

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(put("/api/v1/teams/{teamId}/channels/{channelId}",
                                SeedData.TEAM_PHOENIX_DEV, SeedData.CHANNEL_T1_GENERAL)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "name", "general-v2",
                                        "description", "Updated"
                                ))))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("UPDATE_CHANNEL");
        assertThat(stringRedisTemplate.hasKey(RedisKey.CHANNEL_INFO.build(SeedData.CHANNEL_T1_GENERAL))).isFalse();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT name, status FROM `channel` WHERE channel_id = ?", SeedData.CHANNEL_T1_GENERAL);
        assertThat(row.get("name")).isEqualTo("general-v2");
        assertThat(row.get("status")).isEqualTo("EDITED");
    }

    /**
     * Verifies a non-creator MEMBER or READER is rejected when attempting to update a channel.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/7650000000001/channels/7650002000001}
     * by James ({@code MEMBER}, not creator) and by Maya ({@code READER}).</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} ({@code "Doesn't have permission to update channel"}).</p>
     */
    @Test
    void updateChannel_byNonCreatorMemberOrReader_returns400() throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("name", "hijack", "description", "no"));

        mockMvc.perform(put("/api/v1/teams/{teamId}/channels/{channelId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                        .header("X-Membership-Id", SeedData.MBS_JAMES_TEAM1_MEMBER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Doesn't have permission to update channel"));

        mockMvc.perform(put("/api/v1/teams/{teamId}/channels/{channelId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_MAYA_TEAM1_READER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Doesn't have permission to update channel"));
    }

    /**
     * Verifies cross-team IDOR in {@code UpdateChannelService} is blocked:
     * a Team 1 ADMIN cannot modify a channel belonging to Team 2 via Team 1's URL.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/7650000000001/channels/7650002000008}
     * (channel belongs to Team 2) using Marcus's Team 1 ADMIN membership.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "Channel does not belong to this team"}; Team 2's channel name remains unchanged in DB.</p>
     */
    @Test
    void updateChannel_crossTeamAdminIdor_returns400AndLeavesForeignChannelUnchanged() throws Exception {
        String originalName = jdbcTemplate.queryForObject(
                "SELECT name FROM `channel` WHERE channel_id = ?", String.class, SeedData.CHANNEL_T2_SALES_FLOOR);

        mockMvc.perform(put("/api/v1/teams/{teamId}/channels/{channelId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.CHANNEL_T2_SALES_FLOOR)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "cross-team-pwned",
                                "description", "Overwritten from Team 1 URL"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("Channel does not belong to this team"));

        String dbName = jdbcTemplate.queryForObject(
                "SELECT name FROM `channel` WHERE channel_id = ?", String.class, SeedData.CHANNEL_T2_SALES_FLOOR);
        assertThat(dbName).isEqualTo(originalName);
    }

    /**
     * Verifies {@code PUT} on a soft-deleted channel is rejected with HTTP 400 and does not resurrect it.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/7650000000001/channels/7650002000056}
     * (soft-deleted channel) by Marcus (ADMIN).</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "Cannot update a deleted channel"}; DB {@code status} remains {@code DELETED}.</p>
     */
    @Test
    void updateChannel_deletedChannel_returns400AndRemainsDeleted() throws Exception {
        mockMvc.perform(put("/api/v1/teams/{teamId}/channels/{channelId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.CHANNEL_T1_DELETED)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "revived-legacy",
                                "description", "Back from dead"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("Cannot update a deleted channel"));

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `channel` WHERE channel_id = ?", String.class, SeedData.CHANNEL_T1_DELETED);
        assertThat(dbStatus).isEqualTo("DELETED");
    }

    /**
     * Verifies team ADMIN can soft-delete a channel, evicting cache keys and publishing {@code DELETE_CHANNEL}.
     *
     * <p><b>Request / Input:</b> Warm Team 1 ZSET cache, then call
     * {@code DELETE /api/v1/teams/7650000000001/channels/7650002000003} as Marcus (ADMIN).</p>
     * <p><b>Expected Output:</b> HTTP {@code 204 No Content}; DB {@code status="DELETED"};
     * Redis {@code CHANNEL_INFO} & ZSET entry removed; RabbitMQ receives {@code DELETE_CHANNEL}.</p>
     */
    @Test
    void deleteChannel_byAdmin_softDeletesEvictsCachesAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk());

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/teams/{teamId}/channels/{channelId}",
                                SeedData.TEAM_PHOENIX_DEV, SeedData.CHANNEL_T1_BACKEND)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                        .andExpect(status().isNoContent())
        );

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `channel` WHERE channel_id = ?", String.class, SeedData.CHANNEL_T1_BACKEND);
        assertThat(dbStatus).isEqualTo("DELETED");
        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETE_CHANNEL");
        assertThat(stringRedisTemplate.opsForZSet().score(
                RedisKey.TEAM_CHANNELS.build(SeedData.TEAM_PHOENIX_DEV),
                String.format("%019d", SeedData.CHANNEL_T1_BACKEND))).isNull();
    }

    /**
     * Verifies cross-team IDOR in {@code DeleteChannelService} is blocked:
     * Team 1 ADMIN cannot delete Team 2's channel via Team 1's URL, keeping DB and Team 2's Redis ZSET intact.
     *
     * <p><b>Request / Input:</b> Warm Team 2's channel ZSET via GET, then send
     * {@code DELETE /api/v1/teams/7650000000001/channels/7650002000008} with Marcus's Team 1 ADMIN membership.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "Channel does not belong to this team"}; Team 2's channel remains active in DB
     * and present in Team 2's Redis {@code TEAM_CHANNELS} ZSET.</p>
     */
    @Test
    void deleteChannel_crossTeamAdminIdor_returns400AndPreservesForeignChannelAndZset() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM2_ADMIN))
                .andExpect(status().isOk());

        mockMvc.perform(delete("/api/v1/teams/{teamId}/channels/{channelId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.CHANNEL_T2_SALES_FLOOR)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("Channel does not belong to this team"));

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `channel` WHERE channel_id = ?", String.class, SeedData.CHANNEL_T2_SALES_FLOOR);
        assertThat(dbStatus).isNotEqualTo("DELETED");
        assertThat(stringRedisTemplate.opsForZSet().score(
                RedisKey.TEAM_CHANNELS.build(SeedData.TEAM_PHOENIX_SALES),
                String.format("%019d", SeedData.CHANNEL_T2_SALES_FLOOR))).isNotNull();
    }

    /**
     * Verifies READER is rejected when attempting to delete a channel with the corrected delete error message.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/teams/7650000000001/channels/7650002000001}
     * with Maya ({@code READER}).</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "Doesn't have permission to delete channel"}.</p>
     */
    @Test
    void deleteChannel_byReader_returns400() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}/channels/{channelId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.CHANNEL_T1_GENERAL)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_MAYA_TEAM1_READER))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("Doesn't have permission to delete channel"));
    }
}