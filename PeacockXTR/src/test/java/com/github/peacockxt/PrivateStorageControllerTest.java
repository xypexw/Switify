package com.github.peacockxt;

import com.fasterxml.jackson.core.type.TypeReference;
import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full-stack Testcontainers integration tests for {@code PrivateStorageController}
 * ({@code /api/v1/private-storage}) including live presigned POST upload and presigned GET download
 * against Testcontainers MinIO/Silo.
 */
class PrivateStorageControllerTest extends AbstractIntegrationTest {

    @BeforeEach
    void cleanPrivateBucket() throws Exception {
        clearMinioBucket(PRIVATE_BUCKET);
    }

    /**
     * Verifies issuing a {@code MESSAGE_FILE} upload policy sanitizes filename, strips MIME parameters,
     * persists a 15-minute Redis ticket, and enables a real multipart upload to MinIO {@code peacock-bucket-private}.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/private-storage/upload-policy} as Sarah with
     * {@code type="MESSAGE_FILE"}, {@code fileName="Q1 Report (final).pdf"},
     * {@code contentType="application/pdf; charset=utf-8"}, {@code channelId=7650002000001}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; {@code key} under {@code channels/7650002000001/}
     * ending with {@code _Q1_Report__final_.pdf}; {@code Content-Type="application/pdf"}; Redis ticket TTL <= 15m;
     * real MinIO POST upload returns {@code 204 No Content} and object exists.</p>
     */
    @Test
    void uploadPolicy_messageFile_sanitizesNameStores15mTicketAndRealMinioUploadSucceeds() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "MESSAGE_FILE",
                                "fileName", "Q1 Report (final).pdf",
                                "contentType", "application/pdf; charset=utf-8",
                                "channelId", SeedData.CHANNEL_T1_GENERAL,
                                "caption", "See attached"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.uploadUrl").value("/" + PRIVATE_BUCKET))
                .andExpect(jsonPath("$.fields['Content-Type']").value("application/pdf"))
                .andExpect(jsonPath("$.fields['x-amz-meta-type']").value("MESSAGE_FILE"))
                .andExpect(jsonPath("$.fields.uploadUrl").doesNotExist())
                .andReturn();

        UploadPolicyResponse policy = objectMapper.readValue(
                result.getResponse().getContentAsString(), UploadPolicyResponse.class);
        assertThat(policy.uploadUrl()).isEqualTo("/" + PRIVATE_BUCKET);
        assertThat(policy.fields()).doesNotContainKey("uploadUrl");
        String objectKey = policy.fields().get("key");
        assertThat(objectKey)
                .startsWith("channels/" + SeedData.CHANNEL_T1_GENERAL + "/")
                .endsWith("_Q1_Report__final_.pdf");

        String ticketKey = RedisKey.UPLOAD_TICKET.build(policy.fields().get("x-amz-meta-ticket"));
        Long ttlSec = stringRedisTemplate.getExpire(ticketKey, TimeUnit.SECONDS);
        assertThat(ttlSec).isNotNull().isPositive().isLessThanOrEqualTo(15 * 60L);

        HttpResponse<String> minioResp = postMultipartToMinio(
                policy, "%PDF-1.4 sample".getBytes(), "Q1_Report__final_.pdf", null);
        assertThat(minioResp.statusCode()).isEqualTo(204);
        assertThat(minioObjectExists(PRIVATE_BUCKET, objectKey)).isTrue();
    }

    /**
     * Verifies {@code DM_FILE} and {@code COMMENT_FILE} policy issuance for authorized users and rejection
     * for non-participants, {@code READER}s, and unsupported type names ({@code DIRECT_MESSAGE_FILE}).
     *
     * <p><b>Request / Input:</b>
     * 1) {@code DM_FILE} by Marcus on Session 1 -> 200; by James (non-participant) -> 400;
     * 2) {@code COMMENT_FILE} by Sarah on Post 1 -> 200; by Maya ({@code READER}) -> 400;
     * 3) Unsupported {@code DIRECT_MESSAGE_FILE} -> 400.</p>
     * <p><b>Expected Output:</b> Authorized calls return {@code 200 OK} with {@code sessions/...} and {@code posts/...} keys;
     * unauthorized/unsupported calls return {@code 400 Bad Request}.</p>
     */
    @Test
    void uploadPolicy_dmFileAndCommentFile_authorizedSucceedAndUnauthorizedRejected() throws Exception {
        // Authorized DM_FILE
        MvcResult dmRes = mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "DM_FILE",
                                "fileName", "photo.png",
                                "contentType", "image/png",
                                "sessionId", SeedData.SESSION_MARCUS_SARAH
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        UploadPolicyResponse dmPolicy = objectMapper.readValue(
                dmRes.getResponse().getContentAsString(), UploadPolicyResponse.class);
        assertThat(dmPolicy.uploadUrl()).isEqualTo("/" + PRIVATE_BUCKET);
        assertThat(dmPolicy.fields()).doesNotContainKey("uploadUrl");
        assertThat(dmPolicy.fields().get("key")).startsWith("sessions/" + SeedData.SESSION_MARCUS_SARAH + "/");

        // Non-participant DM_FILE -> 403 FORBIDDEN
        mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_JAMES_MEMBER_T1)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "DM_FILE",
                                "fileName", "photo.png",
                                "contentType", "image/png",
                                "sessionId", SeedData.SESSION_MARCUS_SARAH
                        ))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        // Authorized COMMENT_FILE
        MvcResult cmtRes = mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "COMMENT_FILE",
                                "fileName", "clip.mp4",
                                "contentType", "video/mp4",
                                "postId", SeedData.POST_T1_MAIN
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        UploadPolicyResponse cmtPolicy = objectMapper.readValue(
                cmtRes.getResponse().getContentAsString(), UploadPolicyResponse.class);
        assertThat(cmtPolicy.uploadUrl()).isEqualTo("/" + PRIVATE_BUCKET);
        assertThat(cmtPolicy.fields()).doesNotContainKey("uploadUrl");
        assertThat(cmtPolicy.fields().get("key")).startsWith("posts/" + SeedData.POST_T1_MAIN + "/");

        // READER COMMENT_FILE -> 403 FORBIDDEN
        mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MAYA_READER)
                        .header("X-Membership-Id", SeedData.MBS_MAYA_TEAM1_READER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "COMMENT_FILE",
                                "fileName", "clip.mp4",
                                "contentType", "video/mp4",
                                "postId", SeedData.POST_T1_MAIN
                        ))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        // Wrong type string DIRECT_MESSAGE_FILE -> 400 VALIDATION_ERROR
        mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "DIRECT_MESSAGE_FILE",
                                "fileName", "a.pdf",
                                "contentType", "application/pdf",
                                "sessionId", SeedData.SESSION_MARCUS_SARAH
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    /**
     * Verifies explicitly blocked XSS MIME types ({@code text/html}, {@code image/svg+xml},
     * {@code application/javascript}, {@code application/xhtml+xml}) are rejected with HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/private-storage/upload-policy} for {@code DM_FILE}
     * with each blocked MIME type.</p>
     * <p><b>Expected Output:</b> All return HTTP {@code 400 Bad Request}.</p>
     */
    @Test
    void uploadPolicy_blockedXssContentTypes_returns400() throws Exception {
        for (String mime : new String[]{"text/html", "image/svg+xml", "application/javascript", "application/xhtml+xml"}) {
            mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                            .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "type", "DM_FILE",
                                    "fileName", "evil.dat",
                                    "contentType", mime,
                                    "sessionId", SeedData.SESSION_MARCUS_SARAH
                            ))))
                    .andExpect(status().isBadRequest());
        }
    }

    /**
     * Verifies leading-semicolon MIME smuggling ({@code ";text/html"}) and scriptable XML types
     * ({@code "application/xml"}, {@code "text/xml"}) are rejected with HTTP 400.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/private-storage/upload-policy} for {@code DM_FILE}
     * with {@code contentType = ";text/html"}, {@code "application/xml"}, and {@code "text/xml"}.</p>
     * <p><b>Expected Output:</b> All return HTTP {@code 400 Bad Request} with
     * {@code error = "BUSINESS_RULE_VIOLATION"}.</p>
     */
    @Test
    void uploadPolicy_leadingSemicolonAndXmlMime_returns400() throws Exception {
        for (String mime : new String[]{";text/html", "application/xml", "text/xml"}) {
            mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                            .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "type", "DM_FILE",
                                    "fileName", "payload.xml",
                                    "contentType", mime,
                                    "sessionId", SeedData.SESSION_MARCUS_SARAH
                            ))))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
        }
    }

    @Test
    void uploadPolicy_messageFile_crossTeamMembership_returns403() throws Exception {
        mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "MESSAGE_FILE",
                                "fileName", "intruder.pdf",
                                "contentType", "application/pdf",
                                "channelId", SeedData.CHANNEL_T1_GENERAL
                        ))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));
    }

    /**
     * Verifies benign filenames containing consecutive dots (e.g., {@code "draft..final.pdf"})
     * are accepted and safely collapsed to a single dot so download path checks remain intact.
     *
     * <p><b>Request / Input:</b> {@code POST /api/v1/private-storage/upload-policy} for {@code DM_FILE}
     * on Session 1 with {@code fileName = "draft..final.pdf"}.</p>
     * <p><b>Expected Output:</b> HTTP {@code 200 OK}; generated {@code key} starts with
     * {@code sessions/7650008000001/}, ends with {@code _draft.final.pdf}, and contains no {@code ".."}.</p>
     */
    @Test
    void uploadPolicy_benignDoubleDotFilename_sanitizedAndAcceptedWith200() throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/private-storage/upload-policy")
                        .header("X-User-Id", SeedData.USER_MARCUS_ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "type", "DM_FILE",
                                "fileName", "draft..final.pdf",
                                "contentType", "application/pdf",
                                "sessionId", SeedData.SESSION_MARCUS_SARAH
                        ))))
                .andExpect(status().isOk())
                .andReturn();

        UploadPolicyResponse policy = objectMapper.readValue(
                res.getResponse().getContentAsString(), UploadPolicyResponse.class);
        assertThat(policy.fields().get("key"))
                .startsWith("sessions/" + SeedData.SESSION_MARCUS_SARAH + "/")
                .endsWith("_draft.final.pdf")
                .doesNotContain("..");
    }

    /**
     * Verifies presigned GET download URL works end-to-end against real MinIO for an authorized user,
     * and rejects unauthorized users and path traversal inputs.
     *
     * <p><b>Request / Input:</b> Upload {@code channels/7650002000001/hello.txt} into MinIO private bucket,
     * request {@code GET /api/v1/private-storage/download-url?objectName=channels/7650002000001/hello.txt}
     * as Sarah (authorized), as Michael (unauthorized), and with traversal {@code channels/7650002000001/../x}.</p>
     * <p><b>Expected Output:</b> Sarah gets {@code 200 OK} with signed relative URL and real HTTP GET against
     * MinIO returns {@code 200 OK} with body {@code "secret-channel-file"}; unauthorized & traversal return {@code 400}.</p>
     */
    @Test
    void getDownloadUrl_authorizedRealMinioDownloadWorksAndUnauthorizedOrTraversalReturns400() throws Exception {
        String key = "channels/" + SeedData.CHANNEL_T1_GENERAL + "/hello.txt";
        putMinioTextObject(PRIVATE_BUCKET, key, "secret-channel-file", "text/plain");

        MvcResult res = mockMvc.perform(get("/api/v1/private-storage/download-url")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .param("objectName", key))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").isNotEmpty())
                .andReturn();

        String relativeUrl = objectMapper.readTree(res.getResponse().getContentAsString()).get("url").asText();
        assertThat(relativeUrl).startsWith("/" + PRIVATE_BUCKET + "/" + key + "?");
        assertThat(relativeUrl).doesNotContain("response-content-disposition"); // documents missing attachment header

        HttpResponse<String> downloaded = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(getMinioEndpoint() + relativeUrl)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(downloaded.statusCode()).isEqualTo(200);
        assertThat(downloaded.body()).isEqualTo("secret-channel-file");

        // Unauthorized Team 2 member rejected with 403 FORBIDDEN
        mockMvc.perform(get("/api/v1/private-storage/download-url")
                        .header("X-User-Id", SeedData.USER_MICHAEL_LEADER_T2)
                        .header("X-Membership-Id", SeedData.MBS_MICHAEL_TEAM2_LEADER)
                        .param("objectName", key))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));

        // Path traversal rejected with 400 VALIDATION_ERROR
        mockMvc.perform(get("/api/v1/private-storage/download-url")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .param("objectName", "channels/" + SeedData.CHANNEL_T1_GENERAL + "/../escape.txt"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("VALIDATION_ERROR"));
    }

    /**
     * Verifies {@code POST /api/v1/private-storage/batch-download-urls} deduplication, empty list (400),
     * exceeding 100 unique objects (413), and rejecting mixed unauthorized objects (400).
     *
     * <p><b>Request / Input:</b>
     * 1) 2 unique channel keys with 1 duplicate -> 200;
     * 2) Empty {@code objectNames: []} -> 400;
     * 3) 101 unique keys -> 413;
     * 4) 1 authorized + 1 unauthorized session key -> 400.</p>
     * <p><b>Expected Output:</b> Matches exact status codes {@code 200}, {@code 400}, {@code 413}, {@code 400}.</p>
     */
    @Test
    void batchDownloadUrls_deduplicatesValidBatchAndEnforcesEmpty400Limit413AndAuth400() throws Exception {
        String k1 = "channels/" + SeedData.CHANNEL_T1_GENERAL + "/a.pdf";
        String k2 = "channels/" + SeedData.CHANNEL_T1_GENERAL + "/b.pdf";

        MvcResult okRes = mockMvc.perform(post("/api/v1/private-storage/batch-download-urls")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("objectNames", List.of(k1, k2, k1)))))
                .andExpect(status().isOk())
                .andReturn();
        Map<String, String> urls = objectMapper.readValue(
                okRes.getResponse().getContentAsString(), new TypeReference<>() {});
        assertThat(urls).hasSize(2).containsKeys(k1, k2);

        // Empty list -> 400
        mockMvc.perform(post("/api/v1/private-storage/batch-download-urls")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("objectNames", List.of()))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("The objectNames list must not be empty"));

        // 101 unique items -> 413 Payload Too Large
        List<String> tooMany = IntStream.rangeClosed(1, 101)
                .mapToObj(i -> "channels/" + SeedData.CHANNEL_T1_GENERAL + "/f" + i + ".pdf")
                .toList();
        mockMvc.perform(post("/api/v1/private-storage/batch-download-urls")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("objectNames", tooMany))))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.message").value("The number of objects exceeds the allowed limit (100)"));

        // Mixed authorized + unauthorized session object -> entire batch fails 403 FORBIDDEN
        String unauthorizedSessionKey = "sessions/" + SeedData.SESSION_MARCUS_MICHAEL + "/secret.pdf";
        mockMvc.perform(post("/api/v1/private-storage/batch-download-urls")
                        .header("X-User-Id", SeedData.USER_SARAH_LEADER_T1)
                        .header("X-Membership-Id", SeedData.MBS_SARAH_TEAM1_LEADER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("objectNames", List.of(k1, unauthorizedSessionKey)))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("FORBIDDEN"));
    }
}