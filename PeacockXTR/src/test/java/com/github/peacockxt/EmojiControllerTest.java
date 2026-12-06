package com.github.peacockxt;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code EmojiController}
 * ({@code /api/v1/teams/{teamId}/emojis}).
 */
class EmojiControllerTest extends AbstractIntegrationTest {

    /**
     * Verifies team member retrieves all 10 active seeded custom emojis of Team 1 and warms Redis {@code TEAM_EMOJIS} hash.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/teams/7650000000001/emojis} with {@code X-User-Id: 7650000000002}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK} with 10 {@code EmojiResponse} objects; Redis hash
     * {@code peacockxt:team:7650000000001:emojis} contains 10 entries including {@code "deploy_rocket"}.</p>
     */
    @Test
    void getEmojis_teamMember_returnsAll10ActiveEmojisAndWarmsRedisHash() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/emojis", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(10)));

        String hashKey = RedisKey.TEAM_EMOJIS.build(SeedData.TEAM_PHOENIX_DEV);
        assertThat(stringRedisTemplate.opsForHash().size(hashKey)).isEqualTo(10L);
        assertThat(stringRedisTemplate.opsForHash().hasKey(hashKey, SeedData.EMOJI_T1_DEPLOY_ROCKET)).isTrue();
    }

    /**
     * Verifies non-member, non-existent team, and non-existent user are rejected on {@code GET} with HTTP 400.
     *
     * <p><b>Request / Input:</b>
     * 1) Michael (NOT in Team 1) on Team 1;
     * 2) Non-existent team {@code 999999999999998};
     * 3) Non-existent user {@code 999999999999999}.</p>
     * <p><b>Expected Output:</b> All 3 return HTTP {@code 400 Bad Request} with corresponding messages.</p>
     */
    @Test
    void getEmojis_nonMemberOrUnknownTeamOrUser_returns400() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/emojis", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("User does not belong to this team"));

        mockMvc.perform(get("/api/v1/teams/{teamId}/emojis", SeedData.NON_EXISTENT_TEAM_ID)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("team does not exist"));

        mockMvc.perform(get("/api/v1/teams/{teamId}/emojis", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.NON_EXISTENT_USER_ID))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("user does not exist"));
    }

    /**
     * Verifies deleting a custom emoji soft-deletes in DB, removes hash field from Redis, deletes MinIO object
     * under {@code emojis/}, and publishes {@code DELETE_EMOJI} to RabbitMQ.
     *
     * <p><b>Request / Input:</b> Point {@code deploy_rocket} at MinIO key {@code emojis/7650000000001/test_rocket.webp},
     * upload that object to MinIO public bucket, warm Redis hash, then send
     * {@code DELETE /api/v1/teams/7650000000001/emojis/deploy_rocket} as Sarah.</p>
     * <p><b>Expected Output:</b> HTTP {@code 204 No Content}; DB {@code status="DELETED"}; Redis hash field removed;
     * MinIO object deleted; RabbitMQ receives {@code DELETE_EMOJI}; subsequent GET returns 9 emojis.</p>
     */
    @Test
    void deleteEmoji_existingEmoji_softDeletesEvictsHashDeletesMinioAndEmitsEvent() throws Exception {
        String minioKey = "emojis/" + SeedData.TEAM_PHOENIX_DEV + "/test_rocket.webp";
        putMinioTextObject(PUBLIC_BUCKET, minioKey, "fake-webp", "image/webp");
        jdbcTemplate.update(
                "UPDATE `custom_emoji` SET image_url = ? WHERE team_id = ? AND emoji_name = ?",
                minioKey, SeedData.TEAM_PHOENIX_DEV, SeedData.EMOJI_T1_DEPLOY_ROCKET);

        mockMvc.perform(get("/api/v1/teams/{teamId}/emojis", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(10)));

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/teams/{teamId}/emojis/{emojiName}",
                                SeedData.TEAM_PHOENIX_DEV, SeedData.EMOJI_T1_DEPLOY_ROCKET)
                                .header("X-Idempotency-Key", newIdempotencyKey())
                                .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                        .andExpect(status().isNoContent())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("DELETE_EMOJI");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM `custom_emoji` WHERE team_id = ? AND emoji_name = ?",
                String.class, SeedData.TEAM_PHOENIX_DEV, SeedData.EMOJI_T1_DEPLOY_ROCKET)).isEqualTo("DELETED");
        assertThat(stringRedisTemplate.opsForHash().hasKey(
                RedisKey.TEAM_EMOJIS.build(SeedData.TEAM_PHOENIX_DEV), SeedData.EMOJI_T1_DEPLOY_ROCKET)).isFalse();
        assertThat(minioObjectExists(PUBLIC_BUCKET, minioKey)).isFalse();

        mockMvc.perform(get("/api/v1/teams/{teamId}/emojis", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(9)));
    }

    /**
     * Verifies deleting a non-existent emoji name returns HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code DELETE /api/v1/teams/7650000000001/emojis/does_not_exist} as Marcus.</p>
     * <p><b>Expected Output:</b> HTTP {@code 400 Bad Request} ({@code "emoji does not exist"}).</p>
     */
    @Test
    void deleteEmoji_nonExistentEmojiName_returns400() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}/emojis/{emojiName}",
                        SeedData.TEAM_PHOENIX_DEV, "does_not_exist")
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("emoji does not exist"));
    }

    /**
     * Verifies unauthorized users (non-member and {@code READER}) are rejected when attempting
     * to delete a team's custom emojis, leaving database records intact.
     *
     * <p><b>Request / Input:</b>
     * 1) Michael (NOT in Team 1) calls {@code DELETE /api/v1/teams/7650000000001/emojis/green_check};
     * 2) Maya ({@code READER}) calls {@code DELETE /api/v1/teams/7650000000001/emojis/deploy_rocket}.</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 400 Bad Request} with authorization error messages;
     * zero emojis in Team 1 are marked {@code DELETED}.</p>
     */
    @Test
    void deleteEmoji_nonMemberAndReader_returns400AndPreservesEmojis() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}/emojis/{emojiName}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.EMOJI_T1_GREEN_CHECK)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("User does not belong to this team"));

        mockMvc.perform(delete("/api/v1/teams/{teamId}/emojis/{emojiName}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.EMOJI_T1_DEPLOY_ROCKET)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MAYA_READER))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("User does not have permission to delete emojis"));

        Integer deletedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM `custom_emoji` WHERE team_id = ? AND status = 'DELETED'",
                Integer.class, SeedData.TEAM_PHOENIX_DEV);
        assertThat(deletedCount).isZero();
    }

    /**
     * Verifies deleting an already soft-deleted emoji is rejected with HTTP 400 and the soft-deleted
     * emoji name is immediately available again when requesting a new upload policy.
     *
     * <p><b>Request / Input:</b>
     * 1) Delete {@code deploy_rocket} twice with two distinct idempotency keys;
     * 2) Request {@code POST /api/v1/public-storage/upload-policy} for {@code SERVER_EMOJI} named {@code deploy_rocket}.</p>
     * <p><b>Expected Output:</b> First delete returns HTTP {@code 204 No Content}; second delete returns
     * HTTP {@code 400 Bad Request} ({@code "emoji does not exist"}); upload policy request succeeds with
     * HTTP {@code 200 OK}.</p>
     */
    @Test
    void deleteEmoji_doubleDelete_returns400AndAllowsNameReuse() throws Exception {
        mockMvc.perform(delete("/api/v1/teams/{teamId}/emojis/{emojiName}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.EMOJI_T1_DEPLOY_ROCKET)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/api/v1/teams/{teamId}/emojis/{emojiName}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.EMOJI_T1_DEPLOY_ROCKET)
                        .header("X-Idempotency-Key", newIdempotencyKey())
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("emoji does not exist"));

        mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "SERVER_EMOJI",
                                "teamId", SeedData.TEAM_PHOENIX_DEV,
                                "emojiName", SeedData.EMOJI_T1_DEPLOY_ROCKET
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isNotEmpty());
    }
    /**
     * Verifies idempotency replay returns cached HTTP 204 without re-executing deletion logic.
     *
     * <p><b>Request / Input:</b> Two consecutive {@code DELETE /api/v1/teams/7650000000001/emojis/deploy_rocket}
     * requests sharing the same {@code X-Idempotency-Key}.</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 204 No Content}; second call replays cached status
     * from Redis without re-emitting a RabbitMQ event.</p>
     */
    @Test
    void deleteEmoji_idempotencyReplay_returns204WithoutDuplicateRabbitEvent() throws Exception {
        String ik = newIdempotencyKey();
        mockMvc.perform(delete("/api/v1/teams/{teamId}/emojis/{emojiName}",
                        SeedData.TEAM_PHOENIX_DEV, SeedData.EMOJI_T1_DEPLOY_ROCKET)
                        .header("X-Idempotency-Key", ik)
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                .andExpect(status().isNoContent());

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> replayEvent = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(delete("/api/v1/teams/{teamId}/emojis/{emojiName}",
                                SeedData.TEAM_PHOENIX_DEV, SeedData.EMOJI_T1_DEPLOY_ROCKET)
                                .header("X-Idempotency-Key", ik)
                                .header("X-User-Id", SeedData.USER_MARCUS_ADMIN))
                        .andExpect(status().isNoContent())
        );
        assertThat(replayEvent).isNull();
    }
}
