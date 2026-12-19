package com.github.peacockxt;

import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.net.http.HttpResponse;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code PublicStorageController}
 * ({@code /api/v1/public-storage}) including live S3 Presigned POST uploads against Testcontainers MinIO/Silo.
 */
class PublicStorageControllerTest extends AbstractIntegrationTest {

    @BeforeEach
    void cleanPublicBucket() throws Exception {
        clearMinioBucket(PUBLIC_BUCKET);
    }

    /**
     * Verifies issuing a {@code USER_AVATAR} upload policy returns standard S3 {@code {uploadUrl, fields}}
     * signed for WebP, persists a 35-minute Redis ticket, and enables a real multipart upload directly to
     * MinIO {@code peacock-bucket-public} using {@code fields} verbatim.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/public-storage/upload-policy} with
     * {@code X-User-Id: 7650000000001} and JSON {@code {"type": "USER_AVATAR"}}, followed by real
     * multipart POST of {@code fields} verbatim to {@code uploadUrl}.</p>
     * <p><b>Expected Output:</b> Policy HTTP {@code 200 OK} with {@code uploadUrl="/peacock-bucket-public"},
     * {@code fields.key} matching {@code avatars/7650000000001/*.webp}, {@code fields['Content-Type']="image/webp"},
     * no {@code uploadUrl} inside {@code fields}, Redis ticket TTL <= 35 min; MinIO returns HTTP
     * {@code 204 No Content} and object exists via {@code statObject}.</p>
     */
    @Test
    void uploadPolicy_userAvatar_issuesValidWebpPolicyAndRealMinioUploadSucceeds() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("type", "USER_AVATAR"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploadUrl").value("/" + PUBLIC_BUCKET))
                .andExpect(jsonPath("$.fields['Content-Type']").value("image/webp"))
                .andExpect(jsonPath("$.fields['x-amz-meta-type']").value("USER_AVATAR"))
                .andExpect(jsonPath("$.fields.uploadUrl").doesNotExist())
                .andReturn();

        UploadPolicyResponse policy = objectMapper.readValue(
                result.getResponse().getContentAsString(), UploadPolicyResponse.class);
        assertThat(policy.uploadUrl()).isEqualTo("/" + PUBLIC_BUCKET);
        assertThat(policy.fields()).doesNotContainKey("uploadUrl");
        String objectKey = policy.fields().get("key");
        assertThat(objectKey).startsWith("avatars/" + SeedData.USER_MARCUS_ADMIN + "/").endsWith(".webp");
        String ticketId = policy.fields().get("x-amz-meta-ticket");
        assertThat(ticketId).isNotBlank();

        String ticketKey = RedisKey.UPLOAD_TICKET.build(ticketId);
        assertThat(stringRedisTemplate.hasKey(ticketKey)).isTrue();
        Long ttlSec = stringRedisTemplate.getExpire(ticketKey, TimeUnit.SECONDS);
        assertThat(ttlSec).isNotNull().isPositive().isLessThanOrEqualTo(35 * 60L);

        HttpResponse<String> minioResp = postMultipartToMinio(
                policy, "RIFFxxxxWEBPVP8 ".getBytes(), "avatar.webp", null);
        assertThat(minioResp.statusCode()).isEqualTo(204);
        assertThat(minioObjectExists(PUBLIC_BUCKET, objectKey)).isTrue();
    }

    /**
     * Verifies {@code PublicStorageUploader} strictly separates {@code uploadUrl} from the signed S3
     * {@code fields} map so clients forwarding every key in {@code fields} verbatim to {@code uploadUrl}
     * succeed without hitting MinIO {@code 403 Extra input fields}.
     *
     * <p><b>Request / Input:</b> Issue {@code USER_AVATAR} policy, verify {@code fields} excludes
     * {@code uploadUrl}, and POST all {@code fields} verbatim to MinIO.</p>
     * <p><b>Expected Output:</b> {@code uploadUrl} equals {@code "/peacock-bucket-public"}, {@code fields}
     * has no {@code uploadUrl} key, and MinIO accepts the upload with HTTP {@code 204 No Content}.</p>
     */
    @Test
    void uploadPolicy_separatesUploadUrlFromSignedFields_verbatimFieldsUploadSucceeds204() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("type", "USER_AVATAR"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploadUrl").value("/" + PUBLIC_BUCKET))
                .andExpect(jsonPath("$.fields").isMap())
                .andExpect(jsonPath("$.fields.uploadUrl").doesNotExist())
                .andReturn();

        UploadPolicyResponse policy = objectMapper.readValue(
                result.getResponse().getContentAsString(), UploadPolicyResponse.class);
        assertThat(policy.fields()).doesNotContainKey("uploadUrl");

        HttpResponse<String> minioResp = postMultipartToMinio(
                policy, "RIFFxxxxWEBPVP8 ".getBytes(), "avatar.webp", null);
        assertThat(minioResp.statusCode()).isEqualTo(204);
        assertThat(minioObjectExists(PUBLIC_BUCKET, policy.fields().get("key"))).isTrue();
    }

    /**
     * Verifies {@code SERVER_EMOJI} upload policy signs a 1 MB WebP-locked policy and that real MinIO enforces
     * both the {@code image/webp} MIME lock and the 1 MB size cap.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/public-storage/upload-policy} as Sarah with
     * {@code {"type":"SERVER_EMOJI","teamId":7650000000001,"emojiName":"party_cat_01"}}, then upload
     * (a) invalid {@code image/png}, (b) >1 MB payload, and (c) valid small {@code image/webp}.</p>
     * <p><b>Expected Output:</b> Policy HTTP {@code 200 OK}; MinIO rejects wrong MIME ({@code 403}) and
     * >1 MB upload ({@code 400}/{@code 403}); valid WebP upload succeeds ({@code 204}).</p>
     */
    @Test
    void uploadPolicy_serverEmoji_enforcesWebpMimeAnd1MbSizeOnRealMinio() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "SERVER_EMOJI",
                                "teamId", SeedData.TEAM_PHOENIX_DEV,
                                "emojiName", "party_cat_01"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploadUrl").value("/" + PUBLIC_BUCKET))
                .andExpect(jsonPath("$.fields['x-amz-meta-type']").value("SERVER_EMOJI"))
                .andExpect(jsonPath("$.fields.uploadUrl").doesNotExist())
                .andReturn();

        UploadPolicyResponse policy = objectMapper.readValue(
                result.getResponse().getContentAsString(), UploadPolicyResponse.class);
        String objectKey = policy.fields().get("key");
        assertThat(objectKey).startsWith("emojis/" + SeedData.TEAM_PHOENIX_DEV + "/").endsWith(".webp");

        // Wrong Content-Type rejected by MinIO PostPolicy
        HttpResponse<String> wrongMime = postMultipartToMinio(
                policy, "png-bytes".getBytes(), "cat.png", "image/png");
        assertThat(wrongMime.statusCode()).isEqualTo(403);

        // Oversized (> 1 MB) rejected by MinIO PostPolicy
        byte[] oversized = new byte[1_048_577];
        HttpResponse<String> tooBig = postMultipartToMinio(policy, oversized, "big.webp", null);
        assertThat(tooBig.statusCode()).isIn(400, 403);

        // Valid WebP succeeds
        HttpResponse<String> valid = postMultipartToMinio(policy, "webp-ok".getBytes(), "cat.webp", null);
        assertThat(valid.statusCode()).isEqualTo(204);
        assertThat(minioObjectExists(PUBLIC_BUCKET, objectKey)).isTrue();
    }

    /**
     * Verifies {@code SERVER_EMOJI} and general policy validation rejects invalid emoji names, duplicates,
     * {@code READER} role, non-members, unknown types, and non-existent users.
     *
     * <p><b>Request / Input:</b> 6 invalid {@code POST /api/v1/public-storage/upload-policy} calls:
     * invalid characters in {@code emojiName}, duplicate {@code deploy_rocket}, Maya ({@code READER}),
     * Michael (non-member of Team 1), unknown type {@code "BANNER"}, non-existent user ID.</p>
     * <p><b>Expected Output:</b> All 6 return HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void uploadPolicy_invalidTypeEmojiNameDuplicateReaderNonMemberOrUnknownUser_returnsSemanticErrors() throws Exception {
        // Invalid emojiName regex -> 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "SERVER_EMOJI", "teamId", SeedData.TEAM_PHOENIX_DEV, "emojiName", "bad emoji!"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // Duplicate emojiName -> 409 CONFLICT
        mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "SERVER_EMOJI", "teamId", SeedData.TEAM_PHOENIX_DEV, "emojiName", SeedData.EMOJI_T1_DEPLOY_ROCKET
                        ))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("CONFLICT"));

        // READER role blocked -> 403 FORBIDDEN
        mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "SERVER_EMOJI", "teamId", SeedData.TEAM_PHOENIX_DEV, "emojiName", "reader_try"
                        ))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        // Non-member blocked -> 403 FORBIDDEN
        mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "SERVER_EMOJI", "teamId", SeedData.TEAM_PHOENIX_DEV, "emojiName", "outsider_try"
                        ))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        // Unsupported type -> 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("type", "BANNER"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));

        // Non-existent user -> 401 UNAUTHORIZED
        mockMvc.perform(post("/api/v1/public-storage/upload-policy")
                        .header("X-User-Id", SeedData.NON_EXISTENT_USER_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("type", "USER_AVATAR"))))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("UNAUTHORIZED"));
    }

    /**
     * Verifies {@code GET /api/v1/public-storage/download-url} builds relative public URLs and rejects path traversal.
     *
     * <p><b>Request / Input:</b>
     * 1) {@code GET /api/v1/public-storage/download-url?objectName=avatars/7650000000001/pic.webp};
     * 2) Invalid paths: {@code ../secret}, {@code a\b.webp}, {@code /}, blank.</p>
     * <p><b>Expected Output:</b> Valid key returns {@code 200 OK} with
     * {@code {"url": "/peacock-bucket-public/avatars/7650000000001/pic.webp"}}; all invalid paths return {@code 400}.</p>
     */
    @Test
    void getDownloadUrl_validKeySucceedsAndTraversalRejected400() throws Exception {
        mockMvc.perform(get("/api/v1/public-storage/download-url")
                        .param("objectName", "avatars/7650000000001/pic.webp"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value("/" + PUBLIC_BUCKET + "/avatars/7650000000001/pic.webp"));

        for (String bad : new String[]{"../secret", "a\\b.webp", "/", "   "}) {
            mockMvc.perform(get("/api/v1/public-storage/download-url").param("objectName", bad))
                    .andExpect(status().isBadRequest());
        }
    }

    /**
     * Verifies {@code PublicStorageUploader.getDownloadUrl} strips all leading slashes and rejects
     * slash-only or consecutive-slash paths.
     *
     * <p><b>Request / Input:</b> {@code GET /api/v1/public-storage/download-url} with
     * {@code objectName = "///a.webp"}, {@code "///"}, and {@code "a//b.webp"}.</p>
     * <p><b>Expected Output:</b> {@code "///a.webp"} normalizes to HTTP {@code 200 OK} with
     * {@code {"url": "/peacock-bucket-public/a.webp"}}; {@code "///"} and {@code "a//b.webp"} return
     * HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void getDownloadUrl_normalizesMultipleLeadingSlashesAndRejectsSlashOnlyOrDoubleSlashes() throws Exception {
        mockMvc.perform(get("/api/v1/public-storage/download-url")
                        .param("objectName", "///a.webp"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value("/" + PUBLIC_BUCKET + "/a.webp"));

        for (String bad : new String[]{"///", "a//b.webp"}) {
            mockMvc.perform(get("/api/v1/public-storage/download-url")
                            .param("objectName", bad))
                    .andExpect(status().isBadRequest());
        }
    }
}
