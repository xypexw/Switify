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
 * Full-stack Testcontainers integration tests for {@code PostController}
 * ({@code /api/v1/teams/{teamId}/posts}).
 */
class PostControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies cursor-paginated listing of Team 1's 46 active seeded posts (48 total minus 2 DELETED)
     * in descending order with ISO string timestamps.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/teams/7650000000001/posts} with Marcus's Team 1 headers;
     * 2) {@code GET /api/v1/teams/7650000000001/posts?cursorPostId={lastPostId}}.</p>
     * <p><b>Expected Output:</b> Page 1 returns {@code 200 OK} with 40 active posts (descending,
     * {@code postId} as String, {@code createAt} as ISO-8601 String, deleted posts excluded);
     * Page 2 returns the remaining 6 active posts.</p>
     */
    @Test
    void getPosts_team1_paginates40Then6DescendingAndExcludesDeleted() throws Exception {
        MvcResult page1 = mockMvc.perform(get("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(40)))
                .andExpect(jsonPath("$[0].postId").isString())
                .andExpect(jsonPath("$[0].createAt").isString())
                .andReturn();

        var p1Arr = objectMapper.readTree(page1.getResponse().getContentAsString());
        long prev = Long.MAX_VALUE;
        for (var node : p1Arr) {
            long id = Long.parseLong(node.get("postId").asText());
            assertThat(id).isLessThan(prev);
            assertThat(id).isNotEqualTo(SeedData.POST_T1_DELETED);
            assertThat(node.get("status").asText()).isNotEqualTo("DELETED");
            prev = id;
        }

        mockMvc.perform(get("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .param("cursorPostId", String.valueOf(prev)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(6)));
    }

    /**
     * Verifies single-post detail retrieval returns active posts and rejects deleted or cross-team posts.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/teams/7650000000001/posts/7650004000001} (active Team 1 post);
     * 2) {@code GET /api/v1/teams/7650000000001/posts/7650004000056} (soft-deleted Team 1 post);
     * 3) {@code GET /api/v1/teams/7650000000001/posts/7650004000006} (Team 2 post via Team 1 URL).</p>
     * <p><b>Expected Output:</b> 1) {@code 200 OK}; 2) {@code 400 Bad Request} ({@code "Post has been deleted"});
     * 3) {@code 400 Bad Request} ({@code "Post does not belong to this team"}).</p>
     */
    @Test
    void getPostById_activeSucceedsAndDeletedOrCrossTeamReturns400() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/posts/{postId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.POST_T1_MAIN)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.postId").value(String.valueOf(SeedData.POST_T1_MAIN)));

        mockMvc.perform(get("/api/v1/teams/{teamId}/posts/{postId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.POST_T1_DELETED)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Post has been deleted"));

        mockMvc.perform(get("/api/v1/teams/{teamId}/posts/{postId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.POST_T2_SALES)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Post does not belong to this team"));
    }

    /**
     * Verifies reading posts with a mismatched membership (wrong team) returns HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams/7650000000001/posts} using Marcus's Team 2 membership.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} ({@code "BUSINESS_RULE_VIOLATION"}).</p>
     */
    @Test
    void getPosts_wrongTeamMembership_returns400() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM2_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));
    }

    /**
     * Verifies creating a post persists to MySQL, updates warm Redis ZSET index, and publishes {@code CREATE_POST}.
     *
     * <p><b>Request / Input:</b> Warm Team 1 post ZSET, then send {@code POST /api/v1/teams/7650000000001/posts}
     * as Sarah with JSON {@code {"title":"Integration Test RFC","description":"End-to-end test post"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 201 Created}; RabbitMQ receives {@code CREATE_POST};
     * subsequent GET returns {@code "Integration Test RFC"} at index 0.</p>
     */
    @Test
    void createPost_validMember_persistsUpdatesWarmCacheAndEmitsRabbitEvent() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk());

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(post("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "title", "Integration Test RFC",
                                        "description", "End-to-end test post"
                                ))))
                        .andExpect(status().isCreated())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("CREATE_POST");

        mockMvc.perform(get("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].title").value("Integration Test RFC"));
    }

    /**
     * Verifies a {@code READER} member passing their own real membership ID cannot create a post.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/teams/7650000000001/posts} as Maya
     * ({@code USER_MAYA_READER}, {@code MBS_MAYA_TEAM1_READER}).</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void createPost_readerWithOwnMembership_returns400() throws Exception {
        mockMvc.perform(post("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_MAYA_TEAM1_READER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "Blocked Reader Post",
                                "description", "Should fail"
                        ))))
                .andExpect(status().isBadRequest());
    }

    /**
     * Verifies fake or foreign-team {@code X-Membership-Id} cannot bypass team membership
     * or {@code READER} permission checks on post creation.
     *
     * <p><b>Request / Input:</b>
     * 1) Michael (Team 2 only) calling {@code POST /api/v1/teams/7650000000001/posts} with fake membership ID;
     * 2) Maya ({@code READER}) calling the same endpoint with fake membership ID;
     * 3) Michael calling the same endpoint with his real Team 2 membership ID.</p>
     * <p><b>Expected Output:</b> All three requests return HTTP {@code 400 Bad Request} with
     * {@code error = "BUSINESS_RULE_VIOLATION"}; none of the posts are persisted in MySQL.</p>
     */
    @Test
    void createPost_fakeOrForeignMembershipId_returns400AndDoesNotPersist() throws Exception {
        // 1) Non-member with fake membership ID
        mockMvc.perform(post("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.NON_EXISTENT_MEMBERSHIP_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "Non-Member Spoofed Post",
                                "description", "Should be rejected"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        // 2) READER with fake membership ID
        mockMvc.perform(post("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.NON_EXISTENT_MEMBERSHIP_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "Reader Spoofed Post",
                                "description", "Should be rejected"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        // 3) Team 2 member passing real Team 2 membership against Team 1 URL
        mockMvc.perform(post("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "Cross-Team Post",
                                "description", "Should be rejected"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `post` WHERE title IN ('Non-Member Spoofed Post', 'Reader Spoofed Post', 'Cross-Team Post')",
                Integer.class);
        assertThat(count).isZero();
    }

    /**
     * Verifies null or blank {@code title} returns HTTP 400 instead of HTTP 500 DB constraint error.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code POST /api/v1/teams/7650000000001/posts} with {@code {"title":null,"description":"desc"}};
     * 2) {@code POST /api/v1/teams/7650000000001/posts} with {@code {"title":"   ","description":"desc"}}.</p>
     * <p><b>Expected Output:</b> Both requests return HTTP {@code 400 Bad Request} with
     * {@code error = "BUSINESS_RULE_VIOLATION"}.</p>
     */
    @Test
    void createPost_nullOrBlankTitle_returns400() throws Exception {
        mockMvc.perform(post("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":null,\"description\":\"desc\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        mockMvc.perform(post("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"   \",\"description\":\"desc\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));
    }

    /**
     * Verifies post creator can update their post, evicting {@code POST_DATA} and emitting {@code UPDATE_POST}.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/7650000000001/posts/7650004000002}
     * by James (creator) with {@code {"title":"GraphQL RFC v2","description":"Revised"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="UPDATED"}; {@code POST_DATA} evicted;
     * RabbitMQ receives {@code UPDATE_POST}.</p>
     */
    @Test
    void updatePost_byCreator_updatesDbEvictsCacheAndEmitsEvent() throws Exception {
        stringRedisTemplate.opsForValue().set(RedisKey.POST_DATA.build(SeedData.POST_T1_BY_JAMES), "{}");

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(put("/api/v1/teams/{teamId}/posts/{postId}",
                                SeedData.TEAM_PHOENIX_DEV, SeedData.POST_T1_BY_JAMES)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                                .header("X-Membership-Id", SeedData.MBS_JAMES_TEAM1_MEMBER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "title", "GraphQL RFC v2",
                                        "description", "Revised"
                                ))))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("UPDATE_POST");
        assertThat(stringRedisTemplate.hasKey(RedisKey.POST_DATA.build(SeedData.POST_T1_BY_JAMES))).isFalse();

        String dbTitle = jdbcTemplate.queryForObject(
                "SELECT title FROM `post` WHERE post_id = ?", String.class, SeedData.POST_T1_BY_JAMES);
        assertThat(dbTitle).isEqualTo("GraphQL RFC v2");
    }

    /**
     * Verifies non-creator cannot update another user's post.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/teams/7650000000001/posts/7650004000002}
     * by Sarah (not creator of {@code POST_T1_BY_JAMES}).</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void updatePost_byNonCreator_returns400() throws Exception {
        mockMvc.perform(put("/api/v1/teams/{teamId}/posts/{postId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.POST_T1_BY_JAMES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "Unauthorized edit",
                                "description", "nope"
                        ))))
                .andExpect(status().isBadRequest());
    }

    /**
     * Verifies {@code PUT} on a soft-deleted post is rejected with HTTP 400 and does not resurrect it.
     *
     * <p><b>Request / Input:</b> Warm Team 1 ZSET -> soft-delete {@code POST_T1_BY_JAMES} as James ->
     * send {@code PUT /api/v1/teams/7650000000001/posts/7650004000002} as James.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "Cannot update a deleted post"}; DB {@code status} remains {@code DELETED}.</p>
     */
    @Test
    void updatePost_deletedPost_returns400AndRemainsDeleted() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                        .header("X-Membership-Id", SeedData.MBS_JAMES_TEAM1_MEMBER))
                .andExpect(status().isOk());

        mockMvc.perform(delete("/api/v1/teams/{teamId}/posts/{postId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.POST_T1_BY_JAMES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                        .header("X-Membership-Id", SeedData.MBS_JAMES_TEAM1_MEMBER))
                .andExpect(status().isOk());

        mockMvc.perform(put("/api/v1/teams/{teamId}/posts/{postId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.POST_T1_BY_JAMES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                        .header("X-Membership-Id", SeedData.MBS_JAMES_TEAM1_MEMBER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "title", "Resurrected Post",
                                "description", "Should be rejected"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("Cannot update a deleted post"));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `post` WHERE post_id = ?", String.class, SeedData.POST_T1_BY_JAMES))
                .isEqualTo("DELETED");
    }

    /**
     * Verifies team ADMIN can soft-delete another member's post, evicting post/comment Redis indexes
     * and publishing {@code DELETE_POST}.
     *
     * <p><b>Request / Input:</b> Warm Team 1 ZSET & Post 2 comment index, then send
     * {@code DELETE /api/v1/teams/7650000000001/posts/7650004000002} as Marcus (ADMIN).</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="DELETED"}; Redis {@code TEAM_POST_INDEX}
     * entry and {@code POST_COMMENT_INDEX} removed; RabbitMQ receives {@code DELETE_POST}.</p>
     */
    @Test
    void deletePost_byTeamAdmin_softDeletesRemovesIndexesAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk());
        stringRedisTemplate.opsForZSet().add(
                RedisKey.POST_COMMENT_INDEX.build(SeedData.POST_T1_BY_JAMES), "0000000000000000001", 0.0);

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/teams/{teamId}/posts/{postId}",
                                SeedData.TEAM_PHOENIX_DEV, SeedData.POST_T1_BY_JAMES)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETE_POST");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `post` WHERE post_id = ?", String.class, SeedData.POST_T1_BY_JAMES))
                .isEqualTo("DELETED");
        assertThat(stringRedisTemplate.hasKey(RedisKey.POST_COMMENT_INDEX.build(SeedData.POST_T1_BY_JAMES)))
                .isFalse();
    }

    /**
     * Verifies a non-creator non-ADMIN member (Sarah, role {@code LEADER}) cannot delete James's post.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/teams/7650000000001/posts/7650004000002}
     * as Sarah ({@code LEADER}, not creator, not ADMIN/OWNER).</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void deletePost_byNonCreatorLeader_returns400() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}/posts/{postId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.POST_T1_BY_JAMES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isBadRequest());
    }

    /**
     * Verifies cross-team Admin DELETE IDOR is blocked: Team 1 ADMIN cannot delete Team 2's post
     * via Team 1's URL, keeping DB and Team 2's Redis ZSET intact.
     *
     * <p><b>Request / Input:</b> Warm Team 2 post ZSET, then send
     * {@code DELETE /api/v1/teams/7650000000001/posts/7650004000006} (Team 2 post) with Marcus's Team 1 ADMIN membership.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}
     * and {@code message = "Post does not belong to this team"}; Team 2's post remains active in DB
     * and present in Team 2's Redis {@code TEAM_POST_INDEX} ZSET.</p>
     */
    @Test
    void deletePost_crossTeamAdminIdor_returns400AndPreservesForeignPostAndZset() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/posts", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM2_ADMIN))
                .andExpect(status().isOk());

        mockMvc.perform(delete("/api/v1/teams/{teamId}/posts/{postId}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.POST_T2_SALES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"))
                .andExpect(jsonPath("$.message").value("Post does not belong to this team"));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `post` WHERE post_id = ?", String.class, SeedData.POST_T2_SALES))
                .isNotEqualTo("DELETED");
        assertThat(stringRedisTemplate.opsForZSet().score(
                RedisKey.TEAM_POST_INDEX.build(SeedData.TEAM_PHOENIX_SALES),
                String.format("%019d", SeedData.POST_T2_SALES))).isNotNull();
    }
}