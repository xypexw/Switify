package com.github.peacockxt;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code MinioWebhookController}
 * ({@code POST /api/minio/webhook}) exercising complete Zero-Trust Storage -> MinIO -> Webhook -> MySQL/Redis/RabbitMQ flows.
 */
class StorageWebhookTest extends AbstractIntegrationTest {

    @BeforeEach
    void cleanBuckets() throws Exception {
        clearMinioBucket(PUBLIC_BUCKET);
        clearMinioBucket(PRIVATE_BUCKET);
    }

    private String buildMinioWebhookPayload(
            String eventName,
            String bucket,
            String rawObjectKey,
            long size,
            String ticketId,
            String metaType
    ) throws Exception {
        Map<String, Object> userMeta = new LinkedHashMap<>();
        if (ticketId != null) {
            userMeta.put("X-Amz-Meta-Ticket", ticketId);
        }
        if (metaType != null) {
            userMeta.put("X-Amz-Meta-Type", metaType);
        }

        Map<String, Object> s3Object = new LinkedHashMap<>();
        s3Object.put("key", rawObjectKey);
        s3Object.put("size", size);
        s3Object.put("userMetadata", userMeta);

        Map<String, Object> record = Map.of(
                "eventName", eventName,
                "s3", Map.of(
                        "bucket", Map.of("name", bucket),
                        "object", s3Object
                )
        );
        return objectMapper.writeValueAsString(Map.of("Records", List.of(record)));
    }

    private String encodeObjectKey(String key) {
        return URLEncoder.encode(key, StandardCharsets.UTF_8);
    }

    /**
     * Verifies {@code POST /api/minio/webhook} enforces constant-time Bearer token authentication.
     *
     * <p><b>Request / Input:</b> Three calls to {@code POST /api/minio/webhook}:
     * (1) missing {@code Authorization}, (2) wrong Bearer secret, (3) lowercase {@code bearer} prefix.</p>
     * <p><b>Expected Output:</b> All three return HTTP {@code 401 Unauthorized} with plain text {@code "Unauthorized"}.</p>
     */
    @Test
    void webhook_missingOrInvalidAuthorizationHeader_returns401Unauthorized() throws Exception {
        String payload = "{\"Records\":[]}";

        mockMvc.perform(post("/api/minio/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("Unauthorized"));

        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "Bearer wrong-secret")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("Unauthorized"));

        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "bearer " + TEST_WEBHOOK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("Unauthorized"));
    }

    /**
     * Verifies end-to-end Zero-Trust {@code USER_AVATAR} upload flow: policy -> real MinIO upload ->
     * authenticated webhook -> MySQL {@code avatar_url} updated, Redis profile evicted, old avatar deleted in MinIO.
     *
     * <p><b>Request / Input:</b> Seed old avatar {@code avatars/7650000000001/old.webp}, issue {@code USER_AVATAR} policy,
     * upload new WebP to MinIO, then POST authenticated S3 webhook with URL-encoded key & canonicalized metadata.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK ("Received")}; MySQL {@code user.avatar_url} updated to new key;
     * Redis profile cache and upload ticket deleted; old avatar deleted from MinIO while new avatar remains.</p>
     */
    @Test
    void webhook_userAvatar_endToEndCommitUpdatesDbEvictsProfileAndDeletesOldAvatarInMinio() throws Exception {
        String oldAvatar = "avatars/" + SeedData.USER_MARCUS_ADMIN + "/old.webp";
        putMinioTextObject(PUBLIC_BUCKET, oldAvatar, "old-webp", "image/webp");
        jdbcTemplate.update("UPDATE `user` SET avatar_url = ? WHERE user_id = ?", oldAvatar, SeedData.USER_MARCUS_ADMIN);
        String profileKey = RedisKey.USER_PROFILE.build(SeedData.USER_MARCUS_ADMIN);
        stringRedisTemplate.opsForValue().set(profileKey, "{\"stale\":true}");

        MvcResult policyRes = mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("type", "USER_AVATAR"))))
                .andExpect(status().isOk())
                .andReturn();
        UploadPolicyResponse policy = objectMapper.readValue(
                policyRes.getResponse().getContentAsString(), UploadPolicyResponse.class);
        String objectKey = policy.fields().get("key");
        String ticketId = policy.fields().get("x-amz-meta-ticket");

        HttpResponse<String> uploadResp = postMultipartToMinio(
                policy, "new-avatar-webp".getBytes(), "avatar.webp", null);
        assertThat(uploadResp.statusCode()).isEqualTo(204);

        String webhookBody = buildMinioWebhookPayload(
                "s3:ObjectCreated:Post",
                PUBLIC_BUCKET,
                encodeObjectKey(objectKey),
                15L,
                ticketId,
                "USER_AVATAR"
        );

        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk())
                .andExpect(content().string("Received"));

        assertThat(jdbcTemplate.queryForObject(
                "SELECT avatar_url FROM `user` WHERE user_id = ?", String.class, SeedData.USER_MARCUS_ADMIN))
                .isEqualTo(objectKey);
        assertThat(stringRedisTemplate.hasKey(profileKey)).isFalse();
        assertThat(stringRedisTemplate.hasKey(RedisKey.UPLOAD_TICKET.build(ticketId))).isFalse();
        assertThat(minioObjectExists(PUBLIC_BUCKET, oldAvatar)).isFalse();
        assertThat(minioObjectExists(PUBLIC_BUCKET, objectKey)).isTrue();
    }

    /**
     * Verifies end-to-end Zero-Trust {@code SERVER_EMOJI} flow: policy -> real MinIO upload -> webhook ->
     * MySQL {@code custom_emoji} row committed, warm Redis hash updated, and {@code CREATE_EMOJI} emitted to RabbitMQ.
     *
     * <p><b>Request / Input:</b> Warm Team 1 emoji hash, issue {@code SERVER_EMOJI} policy for {@code "test_wave"},
     * upload WebP to MinIO, then POST authenticated webhook.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK ("Received")}; MySQL row inserted; Redis hash contains
     * {@code "test_wave"}; RabbitMQ topic {@code /topic/team.7650000000001} receives {@code CREATE_EMOJI}.</p>
     */
    @Test
    void webhook_serverEmoji_endToEndCommitPersistsUpdatesWarmHashAndEmitsCreateEmoji() throws Exception {
        mockMvc.perform(get("/api/v1/teams/{teamId}/emojis", SeedData.TEAM_PHOENIX_DEV)
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1))
                .andExpect(status().isOk());

        MvcResult policyRes = mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "SERVER_EMOJI",
                                "teamId", SeedData.TEAM_PHOENIX_DEV,
                                "emojiName", "test_wave"
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        UploadPolicyResponse policy = objectMapper.readValue(
                policyRes.getResponse().getContentAsString(), UploadPolicyResponse.class);
        String objectKey = policy.fields().get("key");
        String ticketId = policy.fields().get("x-amz-meta-ticket");

        assertThat(postMultipartToMinio(policy, "emoji-webp".getBytes(), "wave.webp", null).statusCode())
                .isEqualTo(204);

        String webhookBody = buildMinioWebhookPayload(
                "s3:ObjectCreated:Post",
                PUBLIC_BUCKET,
                encodeObjectKey(objectKey),
                10L,
                ticketId,
                "SERVER_EMOJI"
        );

        String routingKey = WebsocketDestination.TEAM.getDestination(SeedData.TEAM_PHOENIX_DEV);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(post("/api/minio/webhook")
                                .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(webhookBody))
                        .andExpect(status().isOk())
                        .andExpect(content().string("Received"))
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("CREATE_EMOJI");
        String dbImageUrl = jdbcTemplate.queryForObject(
                "SELECT image_url FROM `custom_emoji` WHERE team_id = ? AND emoji_name = 'test_wave'",
                String.class, SeedData.TEAM_PHOENIX_DEV);
        assertThat(dbImageUrl).isEqualTo(objectKey);
        assertThat(stringRedisTemplate.opsForHash().hasKey(
                RedisKey.TEAM_EMOJIS.build(SeedData.TEAM_PHOENIX_DEV), "test_wave")).isTrue();
    }

    /**
     * Verifies end-to-end {@code MESSAGE_FILE} flow commits structured JSON content
     * ({@code type="pdf"}, {@code contentPayload}, {@code fileKey}, {@code fileName}, {@code mimeType}, {@code fileSize})
     * into MySQL {@code message} and broadcasts {@code CREATE_MESSAGE}.
     *
     * <p><b>Request / Input:</b> Issue {@code MESSAGE_FILE} policy for {@code report.pdf} ({@code application/pdf},
     * caption {@code "Q4 PDF"}), upload to MinIO private bucket, then fire authenticated webhook ({@code size = 2048}).</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK ("Received")}; MySQL {@code message.content} parses to exact JSON
     * with {@code type="pdf"}, {@code contentPayload="Q4 PDF"}, {@code fileSize=2048}; RabbitMQ receives {@code CREATE_MESSAGE}.</p>
     */
    @Test
    void webhook_messageFile_endToEndCommitPersistsStructuredJsonAndEmitsCreateMessage() throws Exception {
        MvcResult policyRes = mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "MESSAGE_FILE",
                                "fileName", "report.pdf",
                                "contentType", "application/pdf",
                                "channelId", SeedData.CHANNEL_T1_GENERAL,
                                "caption", "Q4 PDF"
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        UploadPolicyResponse policy = objectMapper.readValue(
                policyRes.getResponse().getContentAsString(), UploadPolicyResponse.class);
        String objectKey = policy.fields().get("key");
        String ticketId = policy.fields().get("x-amz-meta-ticket");

        assertThat(postMultipartToMinio(policy, "%PDF-1.4".getBytes(), "report.pdf", null).statusCode())
                .isEqualTo(204);

        String webhookBody = buildMinioWebhookPayload(
                "s3:ObjectCreated:Post",
                PRIVATE_BUCKET,
                encodeObjectKey(objectKey),
                2048L,
                ticketId,
                "MESSAGE_FILE"
        );

        String routingKey = WebsocketDestination.CHANNEL.getDestination(SeedData.CHANNEL_T1_GENERAL);
        InternalEvent<?> event = captureRabbitEvent(routingKey, () ->
                mockMvc.perform(post("/api/minio/webhook")
                                .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(webhookBody))
                        .andExpect(status().isOk())
        );

        assertThat(event).isNotNull();
        assertThat(event.getEventType()).isEqualTo("CREATE_MESSAGE");

        String latestContent = jdbcTemplate.queryForObject(
                "SELECT content FROM `message` WHERE channel_id = ? ORDER BY message_id DESC LIMIT 1",
                String.class, SeedData.CHANNEL_T1_GENERAL);
        var json = objectMapper.readTree(latestContent);
        assertThat(json.get("type").asText()).isEqualTo("pdf");
        assertThat(json.get("contentPayload").asText()).isEqualTo("Q4 PDF");
        assertThat(json.get("fileKey").asText()).isEqualTo(objectKey);
        assertThat(json.get("fileName").asText()).isEqualTo("report.pdf");
        assertThat(json.get("mimeType").asText()).isEqualTo("application/pdf");
        assertThat(json.get("fileSize").asLong()).isEqualTo(2048L);
    }

    /**
     * Verifies end-to-end {@code DM_FILE} (default filename fallback when caption omitted) and
     * {@code COMMENT_FILE} webhook commits into MySQL and RabbitMQ.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code DM_FILE} ({@code image/png}, no caption) -> upload -> webhook;
     * 2) {@code COMMENT_FILE} ({@code video/mp4}, caption {@code "Demo"}) -> upload -> webhook.</p>
     * <p><b>Expected Output:</b> Both return {@code 200 OK}; DM row has {@code type="image"},
     * {@code contentPayload="snap.png"} and emits {@code CREATE_PRIVATE_MESSAGE}; Comment row has
     * {@code type="video"}, {@code contentPayload="Demo"} and emits {@code CREATE_COMMENT}.</p>
     */
    @Test
    void webhook_dmFileAndCommentFile_endToEndCommitsAndEmitsEvents() throws Exception {
        // DM_FILE
        MvcResult dmPolicyRes = mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "DM_FILE",
                                "fileName", "snap.png",
                                "contentType", "image/png",
                                "sessionId", SeedData.SESSION_MARCUS_SARAH
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        UploadPolicyResponse dmPolicy = objectMapper.readValue(
                dmPolicyRes.getResponse().getContentAsString(), UploadPolicyResponse.class);
        assertThat(postMultipartToMinio(dmPolicy, "png".getBytes(), "snap.png", null).statusCode()).isEqualTo(204);

        InternalEvent<?> dmEvent = captureRabbitEvent(
                WebsocketDestination.PRIVATE_SESSION.getDestination(SeedData.SESSION_MARCUS_SARAH), () ->
                        mockMvc.perform(post("/api/minio/webhook")
                                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(buildMinioWebhookPayload(
                                                "s3:ObjectCreated:Post", PRIVATE_BUCKET,
                                                encodeObjectKey(dmPolicy.fields().get("key")), 512L,
                                                dmPolicy.fields().get("x-amz-meta-ticket"), "DM_FILE")))
                                .andExpect(status().isOk())
        );
        assertThat(dmEvent).isNotNull();
        assertThat(dmEvent.getEventType()).isEqualTo("CREATE_PRIVATE_MESSAGE");

        String latestDm = jdbcTemplate.queryForObject(
                "SELECT content FROM `direct_message` WHERE session_id = ? ORDER BY message_id DESC LIMIT 1",
                String.class, SeedData.SESSION_MARCUS_SARAH);
        var dmJson = objectMapper.readTree(latestDm);
        assertThat(dmJson.get("type").asText()).isEqualTo("image");
        assertThat(dmJson.get("contentPayload").asText()).isEqualTo("snap.png");

        // COMMENT_FILE
        MvcResult cmtPolicyRes = mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "COMMENT_FILE",
                                "fileName", "demo.mp4",
                                "contentType", "video/mp4",
                                "postId", SeedData.POST_T1_MAIN,
                                "caption", "Demo"
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        UploadPolicyResponse cmtPolicy = objectMapper.readValue(
                cmtPolicyRes.getResponse().getContentAsString(), UploadPolicyResponse.class);
        assertThat(postMultipartToMinio(cmtPolicy, "mp4".getBytes(), "demo.mp4", null).statusCode()).isEqualTo(204);

        InternalEvent<?> cmtEvent = captureRabbitEvent(
                WebsocketDestination.POST.getDestination(SeedData.POST_T1_MAIN), () ->
                        mockMvc.perform(post("/api/minio/webhook")
                                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(buildMinioWebhookPayload(
                                                "s3:ObjectCreated:Post", PRIVATE_BUCKET,
                                                encodeObjectKey(cmtPolicy.fields().get("key")), 4096L,
                                                cmtPolicy.fields().get("x-amz-meta-ticket"), "COMMENT_FILE")))
                                .andExpect(status().isOk())
        );
        assertThat(cmtEvent).isNotNull();
        assertThat(cmtEvent.getEventType()).isEqualTo("CREATE_COMMENT");

        String latestCmt = jdbcTemplate.queryForObject(
                "SELECT content FROM `comment` WHERE post_id = ? ORDER BY comment_id DESC LIMIT 1",
                String.class, SeedData.POST_T1_MAIN);
        var cmtJson = objectMapper.readTree(latestCmt);
        assertThat(cmtJson.get("type").asText()).isEqualTo("video");
        assertThat(cmtJson.get("contentPayload").asText()).isEqualTo("Demo");
    }

    /**
     * Verifies Zero-Trust orphan cleanup deletes ticketless uploads in private bucket and public subfolders,
     * while preserving root-level seeded assets in {@code peacock-bucket-public}.
     *
     * <p><b>Request / Input:</b> Put 3 ticketless objects in MinIO and notify webhook for each:
     * (1) {@code peacock-bucket-private/channels/7650002000001/rogue.bin},
     * (2) {@code peacock-bucket-public/avatars/7650000000001/rogue.webp},
     * (3) {@code peacock-bucket-public/default_avatar.webp} (root-level seed).</p>
     * <p><b>Expected Output:</b> All webhooks return {@code 200 OK}; (1) and (2) are deleted from MinIO;
     * (3) is preserved in MinIO.</p>
     */
    @Test
    void webhook_ticketlessUploads_deletesRogueObjectsAndPreservesPublicRootAssets() throws Exception {
        String privateRogue = "channels/" + SeedData.CHANNEL_T1_GENERAL + "/rogue.bin";
        String publicSubRogue = "avatars/" + SeedData.USER_MARCUS_ADMIN + "/rogue.webp";
        String publicRootSeed = "default_avatar.webp";

        putMinioTextObject(PRIVATE_BUCKET, privateRogue, "junk", "application/octet-stream");
        putMinioTextObject(PUBLIC_BUCKET, publicSubRogue, "junk", "image/webp");
        putMinioTextObject(PUBLIC_BUCKET, publicRootSeed, "seed-avatar", "image/webp");

        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(buildMinioWebhookPayload("s3:ObjectCreated:Put", PRIVATE_BUCKET,
                                encodeObjectKey(privateRogue), 4L, null, null)))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(buildMinioWebhookPayload("s3:ObjectCreated:Put", PUBLIC_BUCKET,
                                encodeObjectKey(publicSubRogue), 4L, null, null)))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(buildMinioWebhookPayload("s3:ObjectCreated:Put", PUBLIC_BUCKET,
                                encodeObjectKey(publicRootSeed), 11L, null, null)))
                .andExpect(status().isOk());

        assertThat(minioObjectExists(PRIVATE_BUCKET, privateRogue)).isFalse();
        assertThat(minioObjectExists(PUBLIC_BUCKET, publicSubRogue)).isFalse();
        assertThat(minioObjectExists(PUBLIC_BUCKET, publicRootSeed)).isTrue();
    }

    /**
     * Verifies webhook rejects tampered object key mismatch against the Redis ticket and deletes the rogue object.
     *
     * <p><b>Request / Input:</b> Issue valid {@code USER_AVATAR} ticket for {@code keyA}, upload {@code keyB},
     * and invoke webhook with {@code keyB} + {@code ticketA}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; DB {@code avatar_url} remains {@code "default_avatar"};
     * {@code keyB} is deleted from MinIO.</p>
     */
    @Test
    void webhook_tamperedObjectKeyMismatch_deletesObjectAndSkipsDbCommit() throws Exception {
        MvcResult policyRes = mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("type", "USER_AVATAR"))))
                .andExpect(status().isOk())
                .andReturn();
        UploadPolicyResponse policy = objectMapper.readValue(
                policyRes.getResponse().getContentAsString(), UploadPolicyResponse.class);

        String tamperedKey = "avatars/" + SeedData.USER_SARAH_LEADER_T1 + "/hijack.webp";
        putMinioTextObject(PUBLIC_BUCKET, tamperedKey, "evil", "image/webp");

        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(buildMinioWebhookPayload("s3:ObjectCreated:Post", PUBLIC_BUCKET,
                                encodeObjectKey(tamperedKey), 4L, policy.fields().get("x-amz-meta-ticket"), "USER_AVATAR")))
                .andExpect(status().isOk());

        assertThat(minioObjectExists(PUBLIC_BUCKET, tamperedKey)).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT avatar_url FROM `user` WHERE user_id = ?", String.class, SeedData.USER_MARCUS_ADMIN))
                .isEqualTo("default_avatar");
    }

    /**
     * Verifies duplicate/retried MinIO webhook delivery is idempotent and preserves
     * the already-committed object, while still deleting a hijacked object replaying the same ticket.
     *
     * <p><b>Request / Input:</b>
     * 1) Complete valid {@code USER_AVATAR} upload + webhook delivery #1 (committed);
     * 2) Replay the identical webhook payload #2 (duplicate retry);
     * 3) Upload a rogue object under another key and replay the consumed {@code ticketId}.</p>
     * <p><b>Expected Output:</b> All deliveries return HTTP {@code 200 OK ("Received")}; duplicate retry preserves
     * the committed MinIO object and MySQL {@code avatar_url}; tampered replay deletes the rogue object
     * while keeping the committed object intact.</p>
     */
    @Test
    void webhook_duplicateRetryDelivery_preservesCommittedObjectAndBlocksTamperedReplay() throws Exception {
        MvcResult policyRes = mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("type", "USER_AVATAR"))))
                .andExpect(status().isOk())
                .andReturn();
        UploadPolicyResponse policy = objectMapper.readValue(
                policyRes.getResponse().getContentAsString(), UploadPolicyResponse.class);
        String objectKey = policy.fields().get("key");
        String ticketId = policy.fields().get("x-amz-meta-ticket");

        assertThat(postMultipartToMinio(policy, "valid-avatar".getBytes(), "a.webp", null).statusCode())
                .isEqualTo(204);

        String webhookBody = buildMinioWebhookPayload(
                "s3:ObjectCreated:Post", PUBLIC_BUCKET,
                encodeObjectKey(objectKey), 12L,
                ticketId, "USER_AVATAR");

        // Delivery #1: commits DB & keeps MinIO object
        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk())
                .andExpect(content().string("Received"));
        assertThat(minioObjectExists(PUBLIC_BUCKET, objectKey)).isTrue();

        // Delivery #2 (duplicate retry): ignored safely, object remains intact
        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(webhookBody))
                .andExpect(status().isOk())
                .andExpect(content().string("Received"));

        assertThat(minioObjectExists(PUBLIC_BUCKET, objectKey)).isTrue();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT avatar_url FROM `user` WHERE user_id = ?", String.class, SeedData.USER_MARCUS_ADMIN))
                .isEqualTo(objectKey);

        // Tampered replay: reusing the consumed ticketId with a different key must STILL delete the rogue file
        String rogueKey = "avatars/" + SeedData.USER_SARAH_LEADER_T1 + "/replay-hijack.webp";
        putMinioTextObject(PUBLIC_BUCKET, rogueKey, "evil", "image/webp");
        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(buildMinioWebhookPayload(
                                "s3:ObjectCreated:Post", PUBLIC_BUCKET,
                                encodeObjectKey(rogueKey), 4L,
                                ticketId, "USER_AVATAR")))
                .andExpect(status().isOk());

        assertThat(minioObjectExists(PUBLIC_BUCKET, rogueKey)).isFalse();
        assertThat(minioObjectExists(PUBLIC_BUCKET, objectKey)).isTrue();
    }

    /**
     * Verifies malformed percent-encoding in {@code s3.object.key} is skipped gracefully
     * returning HTTP 200 without crashing the webhook handler.
     *
     * <p><b>Request / Input:</b> Authenticated {@code POST /api/minio/webhook} with
     * {@code s3.object.key = "channels/1/100%ZZ.pdf"}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK ("Received")} without throwing an uncaught exception.</p>
     */
    @Test
    void webhook_malformedPercentEncodingInObjectKey_skippedGracefullyWith200() throws Exception {
        String badKeyPayload = buildMinioWebhookPayload(
                "s3:ObjectCreated:Put", PRIVATE_BUCKET, "channels/1/100%ZZ.pdf", 10L, "t1", "MESSAGE_FILE");

        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badKeyPayload))
                .andExpect(status().isOk())
                .andExpect(content().string("Received"));
    }

    /**
     * Verifies non-creation events ({@code s3:ObjectRemoved:Delete}) and unmanaged buckets are ignored cleanly.
     *
     * <p><b>Request / Input:</b> Authenticated webhook with {@code s3:ObjectRemoved:Delete} on existing private object,
     * and {@code s3:ObjectCreated:Put} on unmanaged bucket {@code "random-bucket"}.</p>
     * <p><b>Expected Output:</b> Both return HTTP {@code 200 OK ("Received")} with zero side effects.</p>
     */
    @Test
    void webhook_nonCreatedEventOrUnmanagedBucket_ignoredSafely() throws Exception {
        String keepKey = "channels/" + SeedData.CHANNEL_T1_GENERAL + "/keep.txt";
        putMinioTextObject(PRIVATE_BUCKET, keepKey, "keep", "text/plain");

        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(buildMinioWebhookPayload(
                                "s3:ObjectRemoved:Delete", PRIVATE_BUCKET, encodeObjectKey(keepKey), 4L, null, null)))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/minio/webhook")
                        .header("Authorization", "Bearer " + TEST_WEBHOOK_SECRET)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(buildMinioWebhookPayload(
                                "s3:ObjectCreated:Put", "unmanaged-bucket", "a/b.txt", 4L, null, null)))
                .andExpect(status().isOk());

        assertThat(minioObjectExists(PRIVATE_BUCKET, keepKey)).isTrue();
    }
}