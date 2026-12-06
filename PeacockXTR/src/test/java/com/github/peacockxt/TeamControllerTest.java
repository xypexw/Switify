package com.github.peacockxt;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code TeamController} ({@code /api/v1/teams}).
 */
class TeamControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies batch team retrieval returns active seeded teams the caller belongs to
     * and populates Redis {@code TEAM_INFO}.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams?teamIds=7650000000001,7650000000002}
     * with {@code X-User-Id: 7650000000001} (Marcus).</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK} returning 2 teams ({@code "Phoenix Dev"} and
     * {@code "Phoenix Sales"}); Redis {@code TEAM_INFO} keys populated for both teams.</p>
     */
    @Test
    void getTeams_validActiveIds_returnsTeamsAndWarmsRedisCache() throws Exception {
        mockMvc.perform(get("/api/v1/teams")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("teamIds", String.valueOf(SeedData.TEAM_PHOENIX_DEV),
                                String.valueOf(SeedData.TEAM_PHOENIX_SALES)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].name").value("Phoenix Dev"))
                .andExpect(jsonPath("$[1].name").value("Phoenix Sales"));

        assertThat(stringRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(SeedData.TEAM_PHOENIX_DEV))).isTrue();
        assertThat(stringRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(SeedData.TEAM_PHOENIX_SALES))).isTrue();
    }

    /**
     * Verifies deleted and non-existent teams are filtered from response
     * without polluting Redis {@code TEAM_INFO} with soft-deleted teams.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams} with {@code X-User-Id: 7650000000001} and
     * {@code teamIds = [7650000000001, 358999327437344768 (DELETED), 999999999999998 (unknown)]}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK} returning only Team 1; soft-deleted team is NOT cached in Redis.</p>
     */
    @Test
    void getTeams_deletedAndUnknownIds_filtersResponseWithoutPollutingRedis() throws Exception {
        mockMvc.perform(get("/api/v1/teams")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("teamIds",
                                String.valueOf(SeedData.TEAM_PHOENIX_DEV),
                                String.valueOf(SeedData.TEAM_DELETED_MASTER),
                                String.valueOf(SeedData.NON_EXISTENT_TEAM_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].teamId").value(SeedData.TEAM_PHOENIX_DEV));

        assertThat(stringRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(SeedData.TEAM_DELETED_MASTER))).isFalse();
    }

    /**
     * Verifies passing more than 100 {@code teamIds} is rejected with HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams?teamIds=1..101} with {@code X-User-Id: 7650000000001}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "Maximum 100 teamIds per request"}.</p>
     */
    @Test
    void getTeams_moreThan100Ids_returns400BusinessRuleViolation() throws Exception {
        String ids = LongStream.rangeClosed(1, 101)
                .mapToObj(String::valueOf)
                .collect(Collectors.joining(","));

        mockMvc.perform(get("/api/v1/teams")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("teamIds", ids))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("Maximum 100 teamIds per request"));
    }

    /**
     * Verifies missing required {@code teamIds} query parameter fails with HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams} with {@code X-User-Id: 7650000000001} and no {@code teamIds}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void getTeams_missingTeamIdsParam_returns400() throws Exception {
        mockMvc.perform(get("/api/v1/teams")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isBadRequest());
    }

    /**
     * Verifies unauthenticated callers are rejected with HTTP 400 and non-members
     * cannot view foreign team metadata.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/teams?teamIds=7650000000003} with zero auth headers;
     * 2) {@code GET /api/v1/teams?teamIds=7650000000003} with Sarah's {@code X-User-Id} (Team 1 only).</p>
     * <p><b>Expected Output:</b>
     * 1) HTTP {@code 400 Bad Request} ({@code "User authentication is required"});
     * 2) HTTP {@code 200 OK} returning an empty list {@code []} without leaking Team 3 metadata.</p>
     */
    @Test
    void getTeams_noAuthOrNonMember_blocksUnauthorizedAccessAndFiltersForeignTeam() throws Exception {
        // 1) Zero auth headers -> 400
        mockMvc.perform(get("/api/v1/teams")
                        .param("teamIds", String.valueOf(SeedData.TEAM_PHOENIX_DESIGN)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("User authentication is required"));

        // 2) Authenticated user (Sarah, Team 1 only) querying Team 3 -> empty list (no metadata leak)
        mockMvc.perform(get("/api/v1/teams")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .param("teamIds", String.valueOf(SeedData.TEAM_PHOENIX_DESIGN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }

    /**
     * Verifies creating a team persists the team + OWNER membership in MySQL and caches team info in Redis.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/teams} as Sarah with JSON
     * {@code {"name":"QA Guild","description":"QA team","type":"ENGINEERING"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 201 Created}; DB {@code status="DEFAULT"};
     * Sarah granted {@code OWNER} membership; Redis {@code TEAM_INFO} populated.</p>
     */
    @Test
    void createTeam_validUser_persistsTeamOwnerMembershipAndCache() throws Exception {
        mockMvc.perform(post("/api/v1/teams")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "QA Guild",
                                "description", "QA team",
                                "type", "ENGINEERING"
                        ))))
                .andExpect(status().isCreated());

        Long newTeamId = jdbcTemplate.queryForObject(
                "SELECT team_id FROM `team` WHERE name = 'QA Guild'", Long.class);
        assertThat(newTeamId).isNotNull();

        String statusDb = jdbcTemplate.queryForObject(
                "SELECT status FROM `team` WHERE team_id = ?", String.class, newTeamId);
        assertThat(statusDb).isEqualTo("DEFAULT");

        String ownerRole = jdbcTemplate.queryForObject(
                "SELECT role FROM `membership` WHERE team_id = ? AND user_id = ?",
                String.class, newTeamId, SeedData.USER_SARAH_LEADER_T1);
        assertThat(ownerRole).isEqualTo("OWNER");

        assertThat(stringRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(newTeamId))).isTrue();
    }

    /**
     * Verifies creating a team with a non-existent user fails with HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/teams} with {@code X-User-Id: 999999999999999}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "User not exist"}.</p>
     */
    @Test
    void createTeam_nonExistentUser_returns400() throws Exception {
        mockMvc.perform(post("/api/v1/teams")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.NON_EXISTENT_USER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "Ghost Team",
                                "description", "Should fail",
                                "type", "DEV"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("User not exist"));
    }

    /**
     * Verifies null or blank {@code name} returns HTTP 400 instead of HTTP 500 DB constraint error.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code POST /api/v1/teams} with {@code {"name":null,"description":"desc","type":"DEV"}};
     * 2) {@code POST /api/v1/teams} with {@code {"name":"   ","description":"desc","type":"DEV"}}.</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 400 Bad Request} with
     * {@code error = "BUSINESS_RULE_VIOLATION"} and {@code message = "Team name must not be blank"}.</p>
     */
    @Test
    void createTeam_nullOrBlankName_returns400() throws Exception {
        mockMvc.perform(post("/api/v1/teams")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":null,\"description\":\"desc\",\"type\":\"DEV\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("Team name must not be blank"));

        mockMvc.perform(post("/api/v1/teams")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"   \",\"description\":\"desc\",\"type\":\"DEV\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));
    }

    /**
     * Verifies idempotency replay prevents duplicate team creation when the same {@code X-Idempotency-Key} is reused.
     *
     * <p><b>Request / Input:</b> Two identical {@code POST /api/v1/teams} calls sharing the same {@code X-Idempotency-Key}.</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 201 Created}; only 1 {@code "Idem Team"} row exists in MySQL.</p>
     */
    @Test
    void createTeam_duplicateIdempotencyKey_replays201WithoutDuplicateDbRow() throws Exception {
        String ik = newIdempotencyKey();
        String payload = objectMapper.writeValueAsString(Map.of(
                "name", "Idem Team",
                "description", "Once only",
                "type", "DEV"
        ));

        mockMvc.perform(post("/api/v1/teams")
                        .header("X-Idempotency-Key", ik)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/teams")
                        .header("X-Idempotency-Key", ik)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated());

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `team` WHERE name = 'Idem Team'", Integer.class);
        assertThat(count).isEqualTo(1);
    }

    /**
     * Verifies updating a team persists {@code description}, {@code type}, and {@code status="UPDATED"},
     * updates cache, and dispatches {@code UPDATE_TEAM} to RabbitMQ.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/7650000000001} as Marcus (ADMIN) with
     * {@code {"description":"New Dev Desc","type":"PLATFORM"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB updated with {@code status="UPDATED"};
     * RabbitMQ topic {@code /topic/team.7650000000001} receives {@code UPDATE_TEAM}.</p>
     */
    @Test
    void updateTeam_validAdmin_updatesDbCacheAndDispatchesRabbitEvent() throws Exception {
        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(put("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DEV)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "description", "New Dev Desc",
                                        "type", "PLATFORM"
                                ))))
                        .andExpect(status().isOk())
        );

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT description, type, status FROM `team` WHERE team_id = ?", SeedData.TEAM_PHOENIX_DEV);
        assertThat(row.get("description")).isEqualTo("New Dev Desc");
        assertThat(row.get("type")).isEqualTo("PLATFORM");
        assertThat(row.get("status")).isEqualTo("UPDATED");
        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("UPDATE_TEAM");
    }

    /**
     * Verifies a non-member cannot overwrite another team's metadata.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/7650000000002} by Sarah (Team 1 only)
     * with {@code {"description":"Hijacked by non-member","type":"HACKED"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "User does not belong to this team"}; Team 2's description remains unchanged.</p>
     */
    @Test
    void updateTeam_nonMemberIdor_returns400AndLeavesForeignTeamUnchanged() throws Exception {
        String originalDesc = jdbcTemplate.queryForObject(
                "SELECT description FROM `team` WHERE team_id = ?", String.class, SeedData.TEAM_PHOENIX_SALES);

        mockMvc.perform(put("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "description", "Hijacked by non-member",
                                "type", "HACKED"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("User does not belong to this team"));

        String desc = jdbcTemplate.queryForObject(
                "SELECT description FROM `team` WHERE team_id = ?", String.class, SeedData.TEAM_PHOENIX_SALES);
        assertThat(desc).isEqualTo(originalDesc);
    }

    /**
     * Verifies {@code PUT /api/v1/teams/{teamId}} rejects updates on a soft-deleted team.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/358999327437344768} (soft-deleted team)
     * by Marcus with {@code {"description":"Revived","type":"ZOMBIE"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "Cannot update a deleted team"}; DB {@code status} remains {@code DELETED}.</p>
     */
    @Test
    void updateTeam_deletedTeam_returns400AndRemainsDeleted() throws Exception {
        mockMvc.perform(put("/api/v1/teams/{teamId}", SeedData.TEAM_DELETED_MASTER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "description", "Revived",
                                "type", "ZOMBIE"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("Cannot update a deleted team"));

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `team` WHERE team_id = ?", String.class, SeedData.TEAM_DELETED_MASTER);
        assertThat(dbStatus).isEqualTo("DELETED");
    }

    /**
     * Verifies deleting a team soft-deletes the team row, purges its memberships, evicts Redis keys,
     * and dispatches {@code DELETE_TEAM} to RabbitMQ.
     *
     * <p><b>Request / Input:</b> Warm Team 3 cache via GET, then send
     * {@code DELETE /api/v1/teams/7650000000003} as Marcus with {@code X-User-Role: ADMIN}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="DELETED"}; Team 3 memberships purged;
     * Redis {@code TEAM_INFO} deleted; RabbitMQ receives {@code DELETE_TEAM}.</p>
     */
    @Test
    void deleteTeam_validAdmin_softDeletesTeamPurgesMembershipsEvictsRedisAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/teams")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .param("teamIds", String.valueOf(SeedData.TEAM_PHOENIX_DESIGN)))
                .andExpect(status().isOk());
        assertThat(stringRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(SeedData.TEAM_PHOENIX_DESIGN))).isTrue();

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DESIGN);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DESIGN)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .header("X-User-Role", "ADMIN"))
                        .andExpect(status().isOk())
        );

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `team` WHERE team_id = ?", String.class, SeedData.TEAM_PHOENIX_DESIGN);
        Integer mbCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `membership` WHERE team_id = ?", Integer.class, SeedData.TEAM_PHOENIX_DESIGN);

        assertThat(dbStatus).isEqualTo("DELETED");
        assertThat(mbCount).isZero();
        assertThat(stringRedisTemplate.hasKey(RedisKey.TEAM_INFO.build(SeedData.TEAM_PHOENIX_DESIGN))).isFalse();
        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETE_TEAM");
    }

    /**
     * Verifies {@code DELETE /api/v1/teams/{teamId}} rejects roles other than {@code OWNER} or {@code ADMIN}.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/teams/7650000000003} with {@code X-User-Role: MEMBER}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} ({@code "Invalid role"}).</p>
     */
    @Test
    void deleteTeam_memberRoleHeader_returns400InvalidRole() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-User-Role", "MEMBER"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid role"));
    }

    /**
     * Verifies a non-member supplying a spoofed {@code X-User-Role: OWNER} header cannot delete another team.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/teams/7650000000003} by Sarah (Team 1 only)
     * with spoofed {@code X-User-Role: OWNER}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "User does not belong to this team"}; Team 3 remains active (not {@code DELETED}).</p>
     */
    @Test
    void deleteTeam_nonMemberWithSpoofedOwnerHeader_returns400AndLeavesTeamActive() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-User-Role", "OWNER"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("User does not belong to this team"));

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `team` WHERE team_id = ?", String.class, SeedData.TEAM_PHOENIX_DESIGN);
        assertThat(dbStatus).isNotEqualTo("DELETED");
    }

    /**
     * Verifies {@code IdempotencyInterceptor} includes HTTP method in its Redis key:
     * calling {@code PUT} and {@code DELETE} on the same URI with the same {@code X-Idempotency-Key}
     * executes both requests independently.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/7650000000003} followed by
     * {@code DELETE /api/v1/teams/7650000000003} reusing the exact same {@code X-Idempotency-Key}.</p>
     * <p><b>Expected Output:</b> Both requests return HTTP {@code 200 OK} and execute independently;
     * final DB {@code status} is {@code "DELETED"}.</p>
     */
    @Test
    void idempotencyInterceptor_putThenDeleteSameUriSameKey_executesBothMethods() throws Exception {
        String sharedIk = newIdempotencyKey();

        mockMvc.perform(put("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", sharedIk)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "description", "Before delete",
                                "type", "DESIGN"
                        ))))
                .andExpect(status().isOk());

        mockMvc.perform(delete("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", sharedIk)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-User-Role", "ADMIN"))
                .andExpect(status().isOk());

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `team` WHERE team_id = ?", String.class, SeedData.TEAM_PHOENIX_DESIGN);
        assertThat(dbStatus).isEqualTo("DELETED");
    }
}