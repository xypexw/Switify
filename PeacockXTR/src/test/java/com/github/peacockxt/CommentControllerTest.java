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
 * Full-stack Testcontainers integration tests for {@code CommentController}
 * ({@code /api/v1/posts/{postId}/comments}).
 */
class CommentControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies cursor-paginated listing of Post 1's 63 active seeded comments (67 total minus 4 DELETED),
     * reply resolution, and populated {@code createdAt} timestamps.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/posts/7650004000001/comments} with Team 1 Marcus headers;
     * 2) {@code GET /api/v1/posts/7650004000001/comments?cursorId={lastIdFromPage1}}.</p>
     * <p><b>Expected Output:</b> Page 1 returns {@code 200 OK} with 50 active comments descending and non-null {@code createdAt};
     * Page 2 returns 13 active comments including {@code COMMENT_P1_REPLY} resolving {@code replyToId = 7650005000001}
     * with populated {@code createdAt} timestamps.</p>
     */
    @Test
    void getComments_post1_paginates50Then13ResolvesReplyAndPopulatesCreatedAt() throws Exception {
        MvcResult page1 = mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(50)))
                .andExpect(jsonPath("$[0].createdAt").value(notNullValue()))
                .andReturn();

        var p1Arr = objectMapper.readTree(page1.getResponse().getContentAsString());
        long prev = Long.MAX_VALUE;
        for (var node : p1Arr) {
            long id = Long.parseLong(node.get("commentId").asText());
            assertThat(id).isLessThan(prev);
            assertThat(id).isNotEqualTo(SeedData.COMMENT_P1_DELETED);
            assertThat(node.get("createdAt").isNull()).isFalse();
            prev = id;
        }

        MvcResult page2 = mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .param("cursorId", String.valueOf(prev)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(13)))
                .andReturn();

        var p2Arr = objectMapper.readTree(page2.getResponse().getContentAsString());
        boolean foundReply = false;
        for (var node : p2Arr) {
            if (String.valueOf(SeedData.COMMENT_P1_REPLY).equals(node.get("commentId").asText())) {
                foundReply = true;
                assertThat(node.get("replyToId").asText()).isEqualTo(String.valueOf(SeedData.COMMENT_P1_BY_JAMES));
                assertThat(node.get("replyContent").asText()).isNotBlank();
                assertThat(node.get("replierId").asText()).isEqualTo(String.valueOf(SeedData.USER_JAMES_MEMBER_T1));
                assertThat(node.get("createdAt").isNull()).isFalse();
            }
        }
        assertThat(foundReply).isTrue();
    }

    /**
     * Verifies reading comments on a soft-deleted post or with mismatched {@code X-Team-Id} returns HTTP 400.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/posts/7650004000056/comments} (deleted post);
     * 2) {@code GET /api/v1/posts/7650004000001/comments} with Team 2 headers ({@code X-Team-Id: 7650000000002}).</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void getComments_deletedPostOrWrongTeam_returns400() throws Exception {
        mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_DELETED)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_SALES)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM2_ADMIN))
                .andExpect(status().isBadRequest());
    }

    /**
     * Verifies creating a comment persists to MySQL, updates warm Redis ZSET, and dispatches {@code CREATE_COMMENT}.
     *
     * <p><b>Request / Input:</b> Warm Post 1 comment ZSET, then send {@code POST /api/v1/posts/7650004000001/comments}
     * as Sarah with JSON {@code {"content":"{\"type\":\"text\",\"contentPayload\":\"Looks solid!\"}","replyToId":7650005000001}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 201 Created}; RabbitMQ topic {@code /topic/post.7650004000001} receives
     * {@code CREATE_COMMENT}; subsequent GET returns the new comment at index 0 with reply metadata.</p>
     */
    @Test
    void createComment_validMember_persistsUpdatesWarmCacheAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk());

        String content = "{\"type\":\"text\",\"contentPayload\":\"Looks solid!\"}";
        String routingKey = WebsocketDestination.POST.getDestination(SeedData.POST_T1_MAIN);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                                .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of(
                                        "content", content,
                                        "replyToId", SeedData.COMMENT_P1_BY_JAMES
                                ))))
                        .andExpect(status().isCreated())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("CREATE_COMMENT");

        mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].content").value(content))
                .andExpect(jsonPath("$[0].replyToId").value(String.valueOf(SeedData.COMMENT_P1_BY_JAMES)));
    }

    /**
     * Verifies READER, foreign-team member, and commenting on a deleted post are all rejected with HTTP 400.
     *
     * <p><b>Request / Input:</b>
     * 1) Maya ({@code READER}) on Post 1;
     * 2) Michael (Team 2 membership) on Team 1 Post 1;
     * 3) Sarah on deleted Post {@code 7650004000056}.</p>
     * <p><b>Expected Output:</b> All 3 requests return HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void createComment_readerOrForeignMemberOrDeletedPost_returns400() throws Exception {
        String body = "{\"content\":\"hello\",\"replyToId\":null}";

        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_MAYA_TEAM1_READER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_DELETED)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
    }

    /**
     * Verifies cross-team / cross-post {@code replyToId} IDOR is blocked with HTTP 400
     * and foreign team comment content is never persisted or leaked.
     *
     * <p><b>Request / Input:</b>
     * 1) Michael (Team 2) posts a secret comment on Team 2 post {@code 7650004000006};
     * 2) Sarah (Team 1 only) attempts {@code POST /api/v1/posts/7650004000001/comments} with {@code replyToId = secretCommentId}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"};
     * no comment referencing {@code secretCommentId} is persisted on Post 1.</p>
     */
    @Test
    void createComment_crossTeamReplyToId_returns400AndDoesNotLeakForeignContent() throws Exception {
        String secretText = "{\"type\":\"text\",\"contentPayload\":\"TOP_SECRET_SALES_DEAL_5M\"}";
        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T2_SALES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("content", secretText))))
                .andExpect(status().isCreated());

        Long secretCommentId = jdbcTemplate.queryForObject(
                "SELECT comment_id FROM `comment` WHERE post_id = ? AND content = ?",
                Long.class, SeedData.POST_T2_SALES, secretText);
        assertThat(secretCommentId).isNotNull();

        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "content", "Probe reply",
                                "replyToId", secretCommentId
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        Integer leakedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `comment` WHERE post_id = ? AND reply_to_id = ?",
                Integer.class, SeedData.POST_T1_MAIN, secretCommentId);
        assertThat(leakedCount).isZero();
    }

    /**
     * Verifies comment creator can update their comment, evicting {@code COMMENT_DATA} and emitting {@code UPDATE_COMMENT}.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/posts/7650004000001/comments/7650005000001}
     * by James (creator) with {@code {"content":"Edited comment body"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="EDITED"}; {@code COMMENT_DATA} deleted;
     * RabbitMQ receives {@code UPDATE_COMMENT}.</p>
     */
    @Test
    void updateComment_byCreator_updatesDbEvictsCacheAndEmitsEvent() throws Exception {
        stringRedisTemplate.opsForValue().set(RedisKey.COMMENT_DATA.build(SeedData.COMMENT_P1_BY_JAMES), "{}");

        String routingKey = WebsocketDestination.POST.getDestination(SeedData.POST_T1_MAIN);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(put("/api/v1/posts/{postId}/comments/{commentId}",
                                SeedData.POST_T1_MAIN, SeedData.COMMENT_P1_BY_JAMES)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                                .header("X-Membership-Id", SeedData.MBS_JAMES_TEAM1_MEMBER)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(Map.of("content", "Edited comment body"))))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("UPDATE_COMMENT");
        assertThat(stringRedisTemplate.hasKey(RedisKey.COMMENT_DATA.build(SeedData.COMMENT_P1_BY_JAMES))).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `comment` WHERE comment_id = ?", String.class, SeedData.COMMENT_P1_BY_JAMES))
                .isEqualTo("EDITED");
    }

    /**
     * Verifies non-creator cannot edit another user's comment and deleted comments cannot be edited.
     *
     * <p><b>Request / Input:</b>
     * 1) Sarah attempts to PUT James's comment {@code 7650005000001};
     * 2) Marcus attempts to PUT deleted comment {@code 7650005000036}.</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void updateComment_nonCreatorOrDeletedComment_returns400() throws Exception {
        mockMvc.perform(put("/api/v1/posts/{postId}/comments/{commentId}",
                        SeedData.POST_T1_MAIN, SeedData.COMMENT_P1_BY_JAMES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"not mine\"}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(put("/api/v1/posts/{postId}/comments/{commentId}",
                        SeedData.POST_T1_MAIN, SeedData.COMMENT_P1_DELETED)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"revive\"}"))
                .andExpect(status().isBadRequest());
    }

    /**
     * Verifies updating a comment with a mismatched {@code {postId}} in the URL path
     * is rejected with HTTP 400 without mutating the comment in DB.
     *
     * <p><b>Request / Input:</b> {@code PUT /api/v1/posts/7650004000002/comments/7650005000001}
     * (comment belongs to Post 1, path specifies Post 2) by James with {@code {"content":"Cross-post edited"}}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"};
     * the comment's {@code content} in DB remains unchanged.</p>
     */
    @Test
    void updateComment_wrongPostIdInPath_returns400AndLeavesCommentUnchanged() throws Exception {
        String originalContent = jdbcTemplate.queryForObject(
                "SELECT content FROM `comment` WHERE comment_id = ?",
                String.class, SeedData.COMMENT_P1_BY_JAMES);

        mockMvc.perform(put("/api/v1/posts/{postId}/comments/{commentId}",
                        SeedData.POST_T1_BY_JAMES, SeedData.COMMENT_P1_BY_JAMES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                        .header("X-Membership-Id", SeedData.MBS_JAMES_TEAM1_MEMBER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"Cross-post edited\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT content FROM `comment` WHERE comment_id = ?",
                String.class, SeedData.COMMENT_P1_BY_JAMES))
                .isEqualTo(originalContent);
    }

    /**
     * Verifies team ADMIN can soft-delete a comment, setting tombstone text, removing from ZSET,
     * emitting {@code DELETE_COMMENT}, and exposing tombstone text on child reply references.
     *
     * <p><b>Request / Input:</b> Warm Post 1 comment ZSET, then send
     * {@code DELETE /api/v1/posts/7650004000001/comments/7650005000001} as Marcus (ADMIN).</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code status="DELETED"} and
     * {@code content="COMMENT HAS BEEN DELETED"}; removed from {@code POST_COMMENT_INDEX};
     * RabbitMQ receives {@code DELETE_COMMENT}.</p>
     */
    @Test
    void deleteComment_byAdmin_writesTombstoneRemovesFromZsetAndEmitsEvent() throws Exception {
        mockMvc.perform(get("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Team-Id", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                .andExpect(status().isOk());

        String routingKey = WebsocketDestination.POST.getDestination(SeedData.POST_T1_MAIN);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/posts/{postId}/comments/{commentId}",
                                SeedData.POST_T1_MAIN, SeedData.COMMENT_P1_BY_JAMES)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                                .header("X-Membership-Id", SeedData.MBS_MARCUS_TEAM1_ADMIN))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETE_COMMENT");
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, content FROM `comment` WHERE comment_id = ?", SeedData.COMMENT_P1_BY_JAMES);
        assertThat(row.get("status")).isEqualTo("DELETED");
        assertThat(row.get("content")).isEqualTo("COMMENT HAS BEEN DELETED");
        assertThat(stringRedisTemplate.opsForZSet().score(
                RedisKey.POST_COMMENT_INDEX.build(SeedData.POST_T1_MAIN),
                String.format("%019d", SeedData.COMMENT_P1_BY_JAMES))).isNull();
    }

    /**
     * Verifies deleting a comment with a non-existent or mismatched {@code {postId}} path variable
     * is rejected with HTTP 400 and does not soft-delete the target comment.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code DELETE /api/v1/posts/999999999999994/comments/7650005000001} (non-existent {@code postId}) by James;
     * 2) {@code DELETE /api/v1/posts/7650004000002/comments/7650005000001} (mismatched {@code postId}) by James.</p>
     * <p><b>Expected Output:</b> Both requests return HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"};
     * the target comment's {@code status} in DB remains active (not {@code DELETED}).</p>
     */
    @Test
    void deleteComment_nonExistentOrWrongPostIdPathVariable_returns400AndLeavesCommentActive() throws Exception {
        mockMvc.perform(delete("/api/v1/posts/{postId}/comments/{commentId}",
                        SeedData.NON_EXISTENT_POST_ID, SeedData.COMMENT_P1_BY_JAMES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                        .header("X-Membership-Id", SeedData.MBS_JAMES_TEAM1_MEMBER))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        mockMvc.perform(delete("/api/v1/posts/{postId}/comments/{commentId}",
                        SeedData.POST_T1_BY_JAMES, SeedData.COMMENT_P1_BY_JAMES)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                        .header("X-Membership-Id", SeedData.MBS_JAMES_TEAM1_MEMBER))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `comment` WHERE comment_id = ?",
                String.class, SeedData.COMMENT_P1_BY_JAMES))
                .isNotEqualTo("DELETED");
    }

    /**
     * Verifies null or blank {@code content} on comment creation is rejected with HTTP 400
     * instead of hitting MySQL {@code NOT NULL} constraint (HTTP 500).
     *
     * <p><b>Request / Input:</b>
     * 1) {@code POST /api/v1/posts/7650004000001/comments} with {@code {"content":null,"replyToId":null}};
     * 2) {@code POST /api/v1/posts/7650004000001/comments} with {@code {"content":"   ","replyToId":null}}.</p>
     * <p><b>Expected Output:</b> Both requests return HTTP {@code 400 Bad Request} with {@code error = "BUSINESS_RULE_VIOLATION"}.</p>
     */
    @Test
    void createComment_nullOrBlankContent_returns400() throws Exception {
        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":null,\"replyToId\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));

        mockMvc.perform(post("/api/v1/posts/{postId}/comments", SeedData.POST_T1_MAIN)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"content\":\"   \",\"replyToId\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BUSINESS_RULE_VIOLATION"));
    }
}