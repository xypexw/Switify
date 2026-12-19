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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code EventController}
 * ({@code /api/v1/teams/{teamId}/events}).
 */
class EventControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies cursor-paginated listing of Team 1's 26 active seeded events (27 total minus 1 DELETED)
     * in descending order, with ISO string timestamps and no {@code numberAttend} field.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/teams/7650000000001/events} with Team 1 Marcus headers;
     * 2) {@code GET /api/v1/teams/7650000000001/events?cursorId={lastEventId}}.</p>
     * <p><b>Expected Output:</b> Page 1 returns {@code 200 OK} with 20 active events (descending,
     * {@code startTime} as ISO-8601 string, no {@code numberAttend}, deleted event
     * {@code 358883241635205120} excluded); Page 2 returns the remaining 6 active events.</p>
     */
    @Test
    void readEvents_team1_paginates20Then6DescendingAndExcludesDeletedAndNumberAttend() throws Exception {
        MvcResult page1 = mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(20)))
                .andExpect(jsonPath("$[0].eventId").isNumber())
                .andExpect(jsonPath("$[0].startTime").isString())
                .andExpect(jsonPath("$[0].numberAttend").doesNotExist())
                .andReturn();

        var p1Arr = objectMapper.readTree(page1.getResponse().getContentAsString());
        long prev = Long.MAX_VALUE;
        for (var node : p1Arr) {
            long id = node.get("eventId").asLong();
            assertThat(id).isLessThan(prev);
            assertThat(id).isNotEqualTo(SeedData.EVENT_T1_DELETED);
            assertThat(node.get("status").asText()).isNotEqualTo("DELETED");
            prev = id;
        }

        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .param("cursorId", String.valueOf(prev)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(6)));
    }

    /**
     * Verifies reading events for a non-existent team returns HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams/999999999999998/events} with Marcus headers.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "Team does not exist"}.</p>
     */
    @Test
    void readEvents_nonExistentTeam_returns404() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.NON_EXISTENT_TEAM_ID)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Team not found"));
    }

    @Test
    void readEvents_missingAuthOrWrongTeamOrDeletedTeam_returnsSemanticErrors() throws Exception {
        // 1) Zero auth headers -> 401 UNAUTHORIZED
        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_SALES))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));

        // 2) Team 1 member trying to read Team 2 events -> 403 FORBIDDEN
        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        // 3) Soft-deleted team -> 404 NOT_FOUND
        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_DELETED_MASTER)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Team not found"));
    }

    /**
     * Verifies creating an event persists to MySQL, updates warm Redis ZSET index, and publishes {@code CREATE_EVENT}.
     *
     * <p><b>Request / Input:</b> Warm Team 1 event ZSET, then call {@code POST /api/v1/teams/7650000000001/events}
     * with {@code X-Idempotency-Key}, Sarah's Team 1 headers, and JSON
     * {@code {"title":"Release Sync","content":"Final checklist","startTime":"2027-01-10T09:00:00","endTime":"2027-01-10T10:00:00"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 201 Created}; RabbitMQ receives {@code CREATE_EVENT} on
     * {@code /topic/team.7650000000001}; subsequent GET returns {@code "Release Sync"} at index 0.</p>
     */
    @Test
    void createEvent_validRequest_persistsUpdatesWarmCacheAndEmitsRabbitEvent() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk());

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(post("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "title", "Release Sync",
                                        "content", "Final checklist",
                                        "startTime", "2027-01-10T09:00:00",
                                        "endTime", "2027-01-10T10:00:00"
                                ))))
                        .andExpect(status().isCreated())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("CREATE_EVENT");

        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].title").value("Release Sync"));
    }

    /**
     * Verifies a non-existent {@code userId} or a member of another team cannot create events in a team.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code POST /api/v1/teams/7650000000002/events} with non-existent {@code X-User-Id: 999999999999999};
     * 2) {@code POST /api/v1/teams/7650000000002/events} with Sarah's Team 1 headers.</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 400 Bad Request} with
     * {@code error = "BUSINESS_RULE_VIOLATION"}; no {@code "Ghost Event"} row is persisted in DB.</p>
     */
    @Test
    void createEvent_nonExistentUserOrForeignMember_returns403AndDoesNotPersist() throws Exception {
        String payload = objectMapper.writeValueAsString(Map.of(
                "title", "Ghost Event",
                "content", "Unauthorized creation attempt",
                "startTime", "2027-02-01T10:00:00",
                "endTime", "2027-02-01T11:00:00"
        ));

        // 1) Non-existent user (not a member of Team 2) -> 403 FORBIDDEN
        mockMvc.perform(post("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.NON_EXISTENT_USER_ID)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM2_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        // 2) Team 1 member targeting Team 2 -> 403 FORBIDDEN
        mockMvc.perform(post("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `event` WHERE title = 'Ghost Event'", Integer.class);
        assertThat(count).isZero();
    }

    @Test
    void createEvent_nullOrBlankTitle_returns400() throws Exception {
        mockMvc.perform(post("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":null,\"content\":\"c\",\"startTime\":\"2027-01-10T09:00:00\",\"endTime\":\"2027-01-10T10:00:00\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(post("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"   \",\"content\":\"c\",\"startTime\":\"2027-01-10T09:00:00\",\"endTime\":\"2027-01-10T10:00:00\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    @Test
    void createEvent_invertedTimesOrDeletedTeam_returns400And404() throws Exception {
        // 1) Inverted time range on an active team -> 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "Time Travel Event",
                                "content", "Ends before it starts",
                                "startTime", "2027-05-10T15:00:00",
                                "endTime", "2027-05-01T08:00:00"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.message").value("Event endTime must be after startTime"));

        // 2) Valid time range on a soft-deleted team -> 404 NOT_FOUND
        mockMvc.perform(post("/api/v1/teams/{teamId}/events", SeedData.TEAM_DELETED_MASTER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "Deleted Team Event",
                                "content", "Should be rejected",
                                "startTime", "2027-05-01T08:00:00",
                                "endTime", "2027-05-01T09:00:00"
                        ))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Team not found"));
    }

    /**
     * Verifies deleting an event soft-deletes it in MySQL, evicts Redis {@code EVENT_DATA} & ZSET entry,
     * and dispatches {@code DELETE_EVENT} to RabbitMQ.
     *
     * <p><b>Request / Input:</b> Warm Team 1 ZSET, then send
     * {@code DELETE /api/v1/teams/7650000000001/events/7650006000001} with Marcus's Team 1 headers.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="DELETED"}; Redis ZSET entry removed;
     * RabbitMQ receives {@code DELETE_EVENT}.</p>
     */
    @Test
    void deleteEvent_existingTeamEvent_softDeletesEvictsCacheAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/events", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk());

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/teams/{teamId}/events/{eventId}",
                                SeedData.TEAM_PHOENIX_DEV, SeedData.EVENT_T1_ACTIVE)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                        .andExpect(status().isOk())
        );

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `event` WHERE event_id = ?", String.class, SeedData.EVENT_T1_ACTIVE);
        assertThat(dbStatus).isEqualTo("DELETED");
        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETE_EVENT");
        assertThat(stringRedisTemplate.opsForZSet().score(
                RedisKey.TEAM_EVENT_INDEX.build(SeedData.TEAM_PHOENIX_DEV),
                String.format("%019d", SeedData.EVENT_T1_ACTIVE))).isNull();
    }

    /**
     * Verifies deleting an event belonging to Team 2 via Team 1's path is rejected with HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/teams/7650000000001/events/7650006000005}
     * (event {@code 7650006000005} belongs to Team 2) with Marcus's Team 1 headers.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} ({@code "Event does not exist"}).</p>
     */
    @Test
    void deleteEvent_crossTeamEventId_returns404() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}/events/{eventId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.EVENT_T2_ACTIVE)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("Event not found in this team"));
    }

    @Test
    void deleteEvent_nonExistentCallerOrForeignMember_returns403AndLeavesEventActive() throws Exception {
        // 1) Non-existent user
        mockMvc.perform(delete("/api/v1/teams/{teamId}/events/{eventId}",
                        SeedData.TEAM_PHOENIX_SALES, SeedData.EVENT_T2_ACTIVE)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.NON_EXISTENT_USER_ID)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM2_ADMIN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        // 2) Team 1 member targeting Team 2's event
        mockMvc.perform(delete("/api/v1/teams/{teamId}/events/{eventId}",
                        SeedData.TEAM_PHOENIX_SALES, SeedData.EVENT_T2_ACTIVE)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `event` WHERE event_id = ?", String.class, SeedData.EVENT_T2_ACTIVE);
        assertThat(dbStatus).isNotEqualTo("DELETED");
    }

    @Test
    void deleteEvent_alreadyDeletedEvent_returns409() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}/events/{eventId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.EVENT_T1_DELETED)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("Event is already deleted"));
    }
}