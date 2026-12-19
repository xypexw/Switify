package com.github.peacockxt;

import com.github.peacockxt.infrastructure.constants.RedisKey;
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
 * Full-stack Testcontainers integration tests for {@code MembershipController}
 * covering the 3-state membership lifecycle ({@code ACTIVE}, {@code PENDING}, {@code DELETED}),
 * self-service Join Team ({@code PUBLIC} vs {@code PRIVATE}), Admin/Owner approval,
 * soft delete + unique-key reactivation, and RBAC / IDOR guards.
 */
class MembershipControllerTest extends AbstractIntegrationTest {

    private static final long USER_TEAM1_OWNER = 7650000000023L;
    private static final long MBS_TEAM1_OWNER = 7650001000024L;

    @Test
    void joinTeam_publicTeam_createsActiveMemberAndGrantsImmediateAccess() throws Exception {
        // Warm Team 2 roster cache & Sarah's membership index before join
        mockMvc.perform(get("/api/v1/teams/{teamId}/memberships", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/users/me/memberships")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk());

        // Sarah joins PUBLIC Team 2 -> immediately ACTIVE (MEMBER)
        MvcResult joinRes = mockMvc.perform(post("/api/v1/teams/{teamId}/memberships/join", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(SeedData.USER_SARAH_LEADER_T1))
                .andExpect(jsonPath("$.teamId").value(SeedData.TEAM_PHOENIX_SALES))
                .andExpect(jsonPath("$.role").value("MEMBER"))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andReturn();

        long newMbsId = objectMapper.readTree(joinRes.getResponse().getContentAsString())
                .get("membershipId").asLong();

        String dbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `membership` WHERE membership_id = ?", String.class, newMbsId);
        assertThat(dbStatus).isEqualTo("ACTIVE");
        assertThat(stringRedisTemplate.hasKey(
                RedisKey.USER_TEAM_MBS.build(SeedData.USER_SARAH_LEADER_T1, SeedData.TEAM_PHOENIX_SALES))).isTrue();

        // Sarah can immediately read Team 2, her membership, and Team 2 channels
        mockMvc.perform(get("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.teamId").value(SeedData.TEAM_PHOENIX_SALES));

        mockMvc.perform(get("/api/v1/teams/{teamId}/memberships/me", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.membershipId").value(newMbsId))
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        mockMvc.perform(get("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk());

        // Duplicate join while ACTIVE -> 409 CONFLICT
        mockMvc.perform(post("/api/v1/teams/{teamId}/memberships/join", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("You are already an active member of this team"));
    }

    @Test
    void joinTeam_privateTeam_createsPendingMemberAndBlocksAllTeamResources() throws Exception {
        // Warm Team 3 roster & Sarah's memberships in Redis first
        MvcResult initialRoster = mockMvc.perform(get("/api/v1/teams/{teamId}/memberships", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andReturn();
        int initialTeam3Count = objectMapper.readTree(initialRoster.getResponse().getContentAsString()).size();

        MvcResult initialSarahMbs = mockMvc.perform(get("/api/v1/users/me/memberships")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk())
                .andReturn();
        int initialSarahCount = objectMapper.readTree(initialSarahMbs.getResponse().getContentAsString()).size();

        // Sarah joins PRIVATE Team 3 -> PENDING
        mockMvc.perform(post("/api/v1/teams/{teamId}/memberships/join", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.role").value("MEMBER"))
                .andExpect(jsonPath("$.status").value("PENDING"));

        // Duplicate join while PENDING -> 409 CONFLICT
        mockMvc.perform(post("/api/v1/teams/{teamId}/memberships/join", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("Your join request is already pending approval"));

        // PENDING member must NOT appear in active roster or active user memberships
        mockMvc.perform(get("/api/v1/teams/{teamId}/memberships", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(initialTeam3Count)));

        mockMvc.perform(get("/api/v1/users/me/memberships")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(initialSarahCount)));

        // Strict PENDING guard across ALL team resources -> 403 FORBIDDEN
        String[] gatedUrls = {
                "/api/v1/teams/" + SeedData.TEAM_PHOENIX_DESIGN,
                "/api/v1/teams/" + SeedData.TEAM_PHOENIX_DESIGN + "/memberships/me",
                "/api/v1/teams/" + SeedData.TEAM_PHOENIX_DESIGN + "/memberships",
                "/api/v1/teams/" + SeedData.TEAM_PHOENIX_DESIGN + "/channels",
                "/api/v1/teams/" + SeedData.TEAM_PHOENIX_DESIGN + "/posts",
                "/api/v1/teams/" + SeedData.TEAM_PHOENIX_DESIGN + "/events",
                "/api/v1/teams/" + SeedData.TEAM_PHOENIX_DESIGN + "/emojis"
        };
        for (String url : gatedUrls) {
            mockMvc.perform(get(url).header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("FORBIDDEN"))
                    .andExpect(jsonPath("$.message").value("Your membership is pending approval"));
        }

        // Bulk team read filters out PENDING Team 3 cleanly
        mockMvc.perform(get("/api/v1/teams")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .param("teamIds",
                                String.valueOf(SeedData.TEAM_PHOENIX_DEV),
                                String.valueOf(SeedData.TEAM_PHOENIX_DESIGN)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].teamId").value(SeedData.TEAM_PHOENIX_DEV));
    }

    @Test
    void approveMembership_onlySameTeamAdminOrOwnerCanListPendingAndApprove() throws Exception {
        // Sarah joins PRIVATE Team 3 -> PENDING
        MvcResult joinRes = mockMvc.perform(post("/api/v1/teams/{teamId}/memberships/join", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isCreated())
                .andReturn();
        long pendingMbsId = objectMapper.readTree(joinRes.getResponse().getContentAsString())
                .get("membershipId").asLong();

        // James creates his own team so he is an OWNER elsewhere (NOT in Team 3)
        mockMvc.perform(post("/api/v1/teams")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "James Private Squad",
                                "description", "Other team",
                                "type", "PRIVATE"
                        ))))
                .andExpect(status().isCreated());

        // Non-admin of Team 3 (Alex=LEADER), Sarah herself (PENDING), and foreign-team OWNER (James) -> 403 on /pending & /approve
        for (long unauthorizedUser : new long[]{
                SeedData.USER_ALEX_LEADER_T3,
                SeedData.USER_SARAH_LEADER_T1,
                SeedData.USER_JAMES_MEMBER_T1
        }) {
            mockMvc.perform(get("/api/v1/teams/{teamId}/memberships/pending", SeedData.TEAM_PHOENIX_DESIGN)
                            .header("X-User-Id", unauthorizedUser))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("FORBIDDEN"));

            mockMvc.perform(put("/api/v1/teams/{teamId}/memberships/{membershipId}/approve",
                            SeedData.TEAM_PHOENIX_DESIGN, pendingMbsId)
                            .header("X-Idempotency-Key", newIdempotencyKey())
                            .header("X-User-Id", unauthorizedUser))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.error").value("FORBIDDEN"));
        }

        // Warm Team 3 roster cache before approval to verify cache sync on approval
        mockMvc.perform(get("/api/v1/teams/{teamId}/memberships", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk());

        // Marcus (Team 3 ADMIN) lists pending requests -> sees Sarah
        mockMvc.perform(get("/api/v1/teams/{teamId}/memberships/pending", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].membershipId").value(pendingMbsId))
                .andExpect(jsonPath("$[0].userId").value(SeedData.USER_SARAH_LEADER_T1))
                .andExpect(jsonPath("$[0].status").value("PENDING"));

        // Marcus approves Sarah -> ACTIVE
        mockMvc.perform(put("/api/v1/teams/{teamId}/memberships/{membershipId}/approve",
                        SeedData.TEAM_PHOENIX_DESIGN, pendingMbsId)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.membershipId").value(pendingMbsId))
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        // Re-approving an already ACTIVE membership -> 409 CONFLICT
        mockMvc.perform(put("/api/v1/teams/{teamId}/memberships/{membershipId}/approve",
                        SeedData.TEAM_PHOENIX_DESIGN, pendingMbsId)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("Only pending memberships can be approved"));

        // Pending list is now empty and Sarah has full ACTIVE access to Team 3
        mockMvc.perform(get("/api/v1/teams/{teamId}/memberships/pending", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        mockMvc.perform(get("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.teamId").value(SeedData.TEAM_PHOENIX_DESIGN));

        mockMvc.perform(get("/api/v1/teams/{teamId}/channels", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk());
    }

    @Test
    void softDeleteAndReactivate_reusesUniqueRowAcrossPublicPrivateAndAdminAdd() throws Exception {
        // Warm James's membership cache in Team 1
        mockMvc.perform(get("/api/v1/teams/{teamId}/memberships/me", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1))
                .andExpect(status().isOk());

        // 1) Marcus kicks James from PUBLIC Team 1 -> soft delete (row retained with status = DELETED)
        mockMvc.perform(delete("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.MBS_JAMES_TEAM1_MEMBER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk());

        String jamesDbStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM `membership` WHERE membership_id = ?",
                String.class, SeedData.MBS_JAMES_TEAM1_MEMBER);
        assertThat(jamesDbStatus).isEqualTo("DELETED");
        assertThat(stringRedisTemplate.hasKey(
                RedisKey.USER_TEAM_MBS.build(SeedData.USER_JAMES_MEMBER_T1, SeedData.TEAM_PHOENIX_DEV))).isFalse();

        // James is immediately locked out (403) and double-delete fails (409)
        mockMvc.perform(get("/api/v1/teams/{teamId}", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        mockMvc.perform(delete("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.MBS_JAMES_TEAM1_MEMBER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"));

        // 2) James re-joins PUBLIC Team 1 -> reactivates the exact same membership row (DELETED -> ACTIVE)
        mockMvc.perform(post("/api/v1/teams/{teamId}/memberships/join", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.membershipId").value(SeedData.MBS_JAMES_TEAM1_MEMBER))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.role").value("MEMBER"));

        Integer jamesRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `membership` WHERE user_id = ? AND team_id = ?",
                Integer.class, SeedData.USER_JAMES_MEMBER_T1, SeedData.TEAM_PHOENIX_DEV);
        assertThat(jamesRows).isEqualTo(1);

        // 3) Alex leaves PRIVATE Team 3 -> DELETED -> re-joins -> reactivates to PENDING -> Admin adds directly -> ACTIVE (LEADER)
        mockMvc.perform(delete("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DESIGN, SeedData.MBS_ALEX_TEAM3_LEADER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_ALEX_LEADER_T3))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/teams/{teamId}/memberships/join", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_ALEX_LEADER_T3))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.membershipId").value(SeedData.MBS_ALEX_TEAM3_LEADER))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.role").value("MEMBER"));

        mockMvc.perform(post("/api/v1/teams/{teamId}/memberships", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetUserId", SeedData.USER_ALEX_LEADER_T3,
                                "role", "LEADER"
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.membershipId").value(SeedData.MBS_ALEX_TEAM3_LEADER))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.role").value("LEADER"));

        // 4) Admin directly re-adds a DELETED member -> reactivates same row (DELETED -> ACTIVE)
        mockMvc.perform(delete("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.MBS_JAMES_TEAM1_MEMBER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/teams/{teamId}/memberships", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetUserId", SeedData.USER_JAMES_MEMBER_T1,
                                "role", "READER"
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.membershipId").value(SeedData.MBS_JAMES_TEAM1_MEMBER))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.role").value("READER"));
    }

    @Test
    void deleteMembership_pendingCancelBySelfAndRejectByAdmin() throws Exception {
        // Sarah joins PRIVATE Team 3 -> PENDING, then cancels her own request
        MvcResult sarahJoin = mockMvc.perform(post("/api/v1/teams/{teamId}/memberships/join", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isCreated())
                .andReturn();
        long sarahPendingId = objectMapper.readTree(sarahJoin.getResponse().getContentAsString())
                .get("membershipId").asLong();

        mockMvc.perform(delete("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DESIGN, sarahPendingId)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `membership` WHERE membership_id = ?", String.class, sarahPendingId))
                .isEqualTo("DELETED");

        // James joins PRIVATE Team 3 -> PENDING; Alex (LEADER) cannot reject (403); Marcus (ADMIN) rejects (200)
        MvcResult jamesJoin = mockMvc.perform(post("/api/v1/teams/{teamId}/memberships/join", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1))
                .andExpect(status().isCreated())
                .andReturn();
        long jamesPendingId = objectMapper.readTree(jamesJoin.getResponse().getContentAsString())
                .get("membershipId").asLong();

        mockMvc.perform(delete("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DESIGN, jamesPendingId)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_ALEX_LEADER_T3))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        mockMvc.perform(delete("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DESIGN, jamesPendingId)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `membership` WHERE membership_id = ?", String.class, jamesPendingId))
                .isEqualTo("DELETED");
    }

    @Test
    void rbacAndInvariants_enforcesRosterOwnerCrossTeamAndRoleRules() throws Exception {
        // 1) Non-member cannot read Team 1 roster -> 403
        mockMvc.perform(get("/api/v1/teams/{teamId}/memberships", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        // 2) Non-admin (Sarah=LEADER) cannot add, update role, or kick others -> 403
        mockMvc.perform(post("/api/v1/teams/{teamId}/memberships", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetUserId", SeedData.USER_MICHAEL_LEADER_T2,
                                "role", "MEMBER"
                        ))))
                .andExpect(status().isForbidden());

        mockMvc.perform(put("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.MBS_JAMES_TEAM1_MEMBER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"ADMIN\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(delete("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.MBS_JAMES_TEAM1_MEMBER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isForbidden());

        // 3) Admin cannot assign OWNER or invalid role -> 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/v1/teams/{teamId}/memberships", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "targetUserId", SeedData.USER_MICHAEL_LEADER_T2,
                                "role", "OWNER"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        mockMvc.perform(put("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.MBS_JAMES_TEAM1_MEMBER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"SUPERUSER\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // 4) Admin cannot modify or kick team OWNER -> 403 FORBIDDEN
        mockMvc.perform(put("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DEV, MBS_TEAM1_OWNER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"MEMBER\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("Cannot modify team owner role"));

        mockMvc.perform(delete("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DEV, MBS_TEAM1_OWNER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("Cannot remove team owner"));

        // 5) Sole OWNER cannot leave team -> 409 CONFLICT
        mockMvc.perform(delete("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DEV, MBS_TEAM1_OWNER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", USER_TEAM1_OWNER))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("Last team owner cannot leave; delete the team instead"));

        // 6) Cross-team update/delete blocked with 404 NOT_FOUND
        mockMvc.perform(put("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"READER\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));

        mockMvc.perform(delete("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));

        // 7) Updating role of a PENDING membership rejected with 409 CONFLICT
        MvcResult pendingRes = mockMvc.perform(post("/api/v1/teams/{teamId}/memberships/join", SeedData.TEAM_PHOENIX_DESIGN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isCreated())
                .andReturn();
        long pendingId = objectMapper.readTree(pendingRes.getResponse().getContentAsString())
                .get("membershipId").asLong();

        mockMvc.perform(put("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DESIGN, pendingId)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"LEADER\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Only active memberships can have their role updated"));

        // 8) Admin successfully updates ACTIVE member role (James MEMBER -> LEADER) and cache refreshes
        mockMvc.perform(put("/api/v1/teams/{teamId}/memberships/{membershipId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.MBS_JAMES_TEAM1_MEMBER)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"role\":\"LEADER\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/teams/{teamId}/memberships/me", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.role").value("LEADER"))
                .andExpect(jsonPath("$.status").value("ACTIVE"));
    }
}
