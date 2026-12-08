package com.github.peacockxt.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.peacockxt.dto.request.BatchDownloadRequest;
import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.infrastructure.cache.models.*;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.storage.PrivateStorageUploader;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import com.github.peacockxt.policy.CommentPolicy;
import com.github.peacockxt.policy.MessagePolicy;
import com.github.peacockxt.service.provider.*;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/private-storage")
@RequiredArgsConstructor
public class PrivateStorageController {

    private static final String TYPE_MESSAGE_FILE = "MESSAGE_FILE";
    private static final String TYPE_DM_FILE = "DM_FILE";
    private static final String TYPE_COMMENT_FILE = "COMMENT_FILE";
    private static final Duration TICKET_TTL = Duration.ofMinutes(15);
    private static final int MAX_BATCH_LIMIT = 100;
    private static final int MAX_FILENAME_LENGTH = 80;

    private final PrivateStorageUploader storageUploader;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final MessagePolicy messagePolicy;
    private final CommentPolicy commentPolicy;
    private final DirectMessageProvider directMessageProvider;
    private final MembershipProvider membershipProvider;
    private final PostProvider postProvider;
    private final PrivateSessionProvider privateSessionProvider;
    private final UserProvider userProvider;
    private final CommentProvider commentProvider;

    public record PrivateUploadPolicyRequest(
            String type,
            String fileName,
            String contentType,
            Long channelId,
            Long sessionId,
            Long postId,
            Long replyToId,
            String caption
    ) {}

    /**
     * Validates domain write permission, persists a single-use Redis upload ticket,
     * and returns a locked PostPolicy bound to the server-generated objectKey and ticketId.
     */
    @PostMapping("/upload-policy")
    public ResponseEntity<UploadPolicyResponse> getUploadPolicy(
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @RequestBody PrivateUploadPolicyRequest request
    ) {
        if (request == null || request.type() == null || request.type().isBlank()) {
            throw new BusinessLogicException("Upload type is required");
        }
        String safeFileName = sanitizeFileName(request.fileName());
        String normalizedType = request.type().trim().toUpperCase(Locale.ROOT);
        String ticketId = UUID.randomUUID().toString();
        String fileUuid = UUID.randomUUID().toString();

        String objectKey;
        switch (normalizedType) {
            case TYPE_MESSAGE_FILE -> {
                if (request.channelId() == null || membershipId == null) {
                    throw new BusinessLogicException("channelId and X-Membership-Id are required for MESSAGE_FILE");
                }
                messagePolicy.validateCanCreateMessage(request.channelId(), membershipId, userId);
                objectKey = "channels/" + request.channelId() + "/" + fileUuid + "_" + safeFileName;
            }
            case TYPE_DM_FILE -> {
                if (request.sessionId() == null) {
                    throw new BusinessLogicException("sessionId is required for DM_FILE");
                }
                if (!userProvider.hasUser(userId)) {
                    throw new BusinessLogicException("User does not exist");
                }
                CachePrivateSession session = privateSessionProvider.getPrivateSession(request.sessionId());
                if (session == null || (!userId.equals(session.getConnectorId()) && !userId.equals(session.getReceiverId()))) {
                    throw new BusinessLogicException("User does not belong to this private session");
                }
                // Verify replyToId belongs to the same private session to block cross-session file upload bypass
                if (request.replyToId() != null) {
                    CacheDirectMessage replyTarget = directMessageProvider.getMessage(request.replyToId());
                    if (replyTarget == null || !request.sessionId().equals(replyTarget.getSessionId())) {
                        throw new BusinessLogicException("Cannot reply to a message from another session");
                    }
                }
                objectKey = "sessions/" + request.sessionId() + "/" + fileUuid + "_" + safeFileName;
            }
            case TYPE_COMMENT_FILE -> {
                if (request.postId() == null || membershipId == null) {
                    throw new BusinessLogicException("postId and X-Membership-Id are required for COMMENT_FILE");
                }
                CacheMembership membership = membershipProvider.getMembership(membershipId);
                CachePost post = postProvider.getPost(request.postId());
                // Validate replyToId upfront when issuing the upload ticket to prevent cross-post bypass
                CacheComment replyTarget = null;
                if(request.replyToId() != null) {
                    replyTarget = commentProvider.getComment(request.replyToId());
                }
                commentPolicy.validateCreateComment(userId, membership, post, request.replyToId(), replyTarget);
                objectKey = "posts/" + request.postId() + "/" + fileUuid + "_" + safeFileName;
            }
            default -> throw new BusinessLogicException("Unsupported private upload type: " + request.type());
        }

        // Validate contentType before persisting the ticket so invalid MIME requests leave zero stale Redis state.
        UploadPolicyResponse policyData = storageUploader.getUploadPolicy(
                objectKey, normalizedType, ticketId, request.contentType()
        );

        Map<String, Object> ticket = new LinkedHashMap<>();
        ticket.put("ticketId", ticketId);
        ticket.put("bucket", storageUploader.getBucketName());
        ticket.put("objectKey", objectKey);
        ticket.put("type", normalizedType);
        ticket.put("userId", userId);
        ticket.put("membershipId", membershipId);
        ticket.put("channelId", request.channelId());
        ticket.put("sessionId", request.sessionId());
        ticket.put("postId", request.postId());
        ticket.put("replyToId", request.replyToId());
        ticket.put("fileName", safeFileName);
        ticket.put("caption", request.caption());
        ticket.put("contentType", policyData.fields().get("Content-Type"));

        saveUploadTicket(ticketId, ticket);
        return ResponseEntity.ok(policyData);
    }

    /**
     * Generates a temporary presigned GET URL (10 min) after enforcing scope/ownership authorization.
     */
    @GetMapping("/download-url")
    public ResponseEntity<Map<String, String>> getDownloadUrl(
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @RequestParam String objectName
    ) {
        validateCanDownloadObject(objectName, userId, membershipId, new HashSet<>());
        String downloadUrl = storageUploader.getDownloadUrl(objectName);
        return ResponseEntity.ok(Map.of("url", downloadUrl));
    }

    /**
     * Batching API: Retrieves presigned GET URLs after validating access to every object scope.
     */
    @PostMapping("/batch-download-urls")
    public ResponseEntity<?> getBatchDownloadUrls(
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @RequestBody BatchDownloadRequest request
    ) {
        if (request == null || request.getObjectNames() == null || request.getObjectNames().isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("message", "The objectNames list must not be empty"));
        }

        List<String> uniqueKeys = new ArrayList<>(new LinkedHashSet<>(request.getObjectNames()));
        if (uniqueKeys.size() > MAX_BATCH_LIMIT) {
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                    .body(Map.of("message", "The number of objects exceeds the allowed limit (" + MAX_BATCH_LIMIT + ")"));
        }

        Set<String> validatedScopes = new HashSet<>();
        for (String objectName : uniqueKeys) {
            validateCanDownloadObject(objectName, userId, membershipId, validatedScopes);
        }

        Map<String, String> response = storageUploader.getBatchDownloadUrls(uniqueKeys);
        return ResponseEntity.ok(response);
    }

    private void validateCanDownloadObject(String objectName, Long userId, Long membershipId, Set<String> validatedScopes) {
        if (objectName == null || objectName.isBlank()
                || objectName.startsWith("/")
                || objectName.contains("..")
                || objectName.contains("\\")) {
            throw new BusinessLogicException("Invalid objectName");
        }
        String[] parts = objectName.split("/", 3);
        if (parts.length < 3 || parts[2].isBlank()) {
            throw new BusinessLogicException("Invalid private object path");
        }

        String scopeType = parts[0];
        long scopeId;
        try {
            scopeId = Long.parseLong(parts[1]);
        } catch (NumberFormatException e) {
            throw new BusinessLogicException("Invalid scope ID in object path");
        }

        String scopeKey = scopeType + ":" + scopeId;
        if (validatedScopes.contains(scopeKey)) {
            return;
        }

        switch (scopeType) {
            case "channels" -> {
                if (membershipId == null) {
                    throw new BusinessLogicException("X-Membership-Id is required to access channel files");
                }
                CacheMembership membership = membershipProvider.getMembership(membershipId);
                if (membership == null || !userId.equals(membership.getUserId())) {
                    throw new BusinessLogicException("Membership does not belong to user");
                }
                messagePolicy.validateCanReadMessage(scopeId, membershipId);
            }
            case "sessions" -> {
                CachePrivateSession session = privateSessionProvider.getPrivateSession(scopeId);
                if (session == null || (!userId.equals(session.getConnectorId()) && !userId.equals(session.getReceiverId()))) {
                    throw new BusinessLogicException("User does not belong to this private session");
                }
            }
            case "posts" -> {
                if (membershipId == null) {
                    throw new BusinessLogicException("X-Membership-Id is required to access post comment files");
                }
                CacheMembership membership = membershipProvider.getMembership(membershipId);
                CachePost post = postProvider.getPost(scopeId);
                if (post == null) {
                    throw new BusinessLogicException("Post not found");
                }
                commentPolicy.validateReadComment(userId, post.getTeamId(), membership, post);
            }
            default -> throw new BusinessLogicException("Unauthorized private object prefix: " + scopeType);
        }

        validatedScopes.add(scopeKey);
    }

    private String sanitizeFileName(String rawFileName) {
        if (rawFileName == null || rawFileName.isBlank()) {
            throw new BusinessLogicException("fileName is required");
        }
        String normalized = rawFileName.trim().replace("\\", "/");
        int lastSlash = normalized.lastIndexOf('/');
        if (lastSlash >= 0) {
            normalized = normalized.substring(lastSlash + 1);
        }
        if (normalized.isBlank() || normalized.equals(".") || normalized.equals("..")) {
            throw new BusinessLogicException("Invalid fileName");
        }

        // Sanitize unsupported characters and collapse consecutive dots (e.g., "draft..final.pdf" -> "draft.final.pdf")
        // so benign filenames are accepted without tripping the ".." path-traversal check on download.
        String cleaned = normalized.replaceAll("[^A-Za-z0-9._-]", "_")
                .replaceAll("\\.{2,}", ".");

        if (cleaned.isBlank() || cleaned.equals(".")) {
            throw new BusinessLogicException("Invalid fileName");
        }
        if (cleaned.length() > MAX_FILENAME_LENGTH) {
            cleaned = cleaned.substring(cleaned.length() - MAX_FILENAME_LENGTH);
        }
        return cleaned;
    }

    private void saveUploadTicket(String ticketId, Map<String, Object> ticket) {
        try {
            String json = objectMapper.writeValueAsString(ticket);
            stringRedisTemplate.opsForValue().set(RedisKey.UPLOAD_TICKET.build(ticketId), json, TICKET_TTL);
        } catch (Exception e) {
            throw new RuntimeException("Failed to persist private upload ticket: " + e.getMessage(), e);
        }
    }
}
