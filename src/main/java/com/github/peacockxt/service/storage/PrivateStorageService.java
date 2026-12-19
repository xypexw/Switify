package com.github.peacockxt.service.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.models.CacheComment;
import com.github.peacockxt.infrastructure.cache.models.CacheDirectMessage;
import com.github.peacockxt.infrastructure.cache.models.CacheMessage;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.storage.PrivateStorageUploader;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.CommentProvider;
import com.github.peacockxt.service.provider.DirectMessageProvider;
import com.github.peacockxt.service.provider.MessageProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;

@Service
@RequiredArgsConstructor
public class PrivateStorageService {

    private static final String TYPE_MESSAGE_FILE = "MESSAGE_FILE";
    private static final String TYPE_DM_FILE = "DM_FILE";
    private static final String TYPE_COMMENT_FILE = "COMMENT_FILE";
    private static final Duration TICKET_TTL = Duration.ofMinutes(15);
    private static final int MAX_BATCH_LIMIT = 100;
    private static final int MAX_FILENAME_LENGTH = 80;

    private final PrivateStorageUploader storageUploader;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final AccessGuard accessGuard;
    private final MessageProvider messageProvider;
    private final DirectMessageProvider directMessageProvider;
    private final CommentProvider commentProvider;

    public UploadPolicyResponse createUploadPolicy(Long userId,
                                                   Long membershipId,
                                                   String type,
                                                   String fileName,
                                                   String contentType,
                                                   Long channelId,
                                                   Long sessionId,
                                                   Long postId,
                                                   Long replyToId,
                                                   String caption) {
        String safeFileName = sanitizeFileName(fileName);
        String normalizedType = type.trim().toUpperCase(Locale.ROOT);
        String ticketId = UUID.randomUUID().toString();
        String fileUuid = UUID.randomUUID().toString();

        String objectKey;
        switch (normalizedType) {
            case TYPE_MESSAGE_FILE -> {
                if (channelId == null) {
                    throw AppException.badRequest("channelId is required for MESSAGE_FILE");
                }
                accessGuard.requireChannelAccess(userId, channelId, null, true);
                if (replyToId != null) {
                    CacheMessage replyTarget = messageProvider.findById(replyToId).orElse(null);
                    if (replyTarget == null || !Objects.equals(channelId, replyTarget.getChannelId())) {
                        throw AppException.notFound("Reply target message does not exist in this channel");
                    }
                }
                objectKey = "channels/" + channelId + "/" + fileUuid + "_" + safeFileName;
            }
            case TYPE_DM_FILE -> {
                if (sessionId == null) {
                    throw AppException.badRequest("sessionId is required for DM_FILE");
                }
                accessGuard.requireSessionParticipant(userId, sessionId);
                if (replyToId != null) {
                    CacheDirectMessage replyTarget = directMessageProvider.findById(replyToId).orElse(null);
                    if (replyTarget == null || !sessionId.equals(replyTarget.getSessionId())) {
                        throw AppException.notFound("Cannot reply to a message from another session");
                    }
                    if (EntityStatus.DELETED.matches(replyTarget.getStatus())) {
                        throw AppException.conflict("Cannot reply to a deleted message");
                    }
                }
                objectKey = "sessions/" + sessionId + "/" + fileUuid + "_" + safeFileName;
            }
            case TYPE_COMMENT_FILE -> {
                if (postId == null) {
                    throw AppException.badRequest("postId is required for COMMENT_FILE");
                }
                accessGuard.requirePostAccess(userId, postId, null, true);
                if (replyToId != null) {
                    CacheComment replyTarget = commentProvider.findById(replyToId)
                            .orElseThrow(() -> AppException.notFound("Replied comment not found"));
                    if (!postId.equals(replyTarget.getPostId())) {
                        throw AppException.notFound("Cannot reply to a comment from another post");
                    }
                    if (EntityStatus.DELETED.matches(replyTarget.getStatus())) {
                        throw AppException.conflict("Cannot reply to a deleted comment");
                    }
                }
                objectKey = "posts/" + postId + "/" + fileUuid + "_" + safeFileName;
            }
            default -> throw AppException.badRequest("Unsupported private upload type: " + type);
        }

        UploadPolicyResponse policyData = storageUploader.getUploadPolicy(
                objectKey, normalizedType, ticketId, contentType
        );

        Map<String, Object> ticket = new LinkedHashMap<>();
        ticket.put("ticketId", ticketId);
        ticket.put("bucket", storageUploader.getBucketName());
        ticket.put("objectKey", objectKey);
        ticket.put("type", normalizedType);
        ticket.put("userId", userId);
        ticket.put("membershipId", membershipId);
        ticket.put("channelId", channelId);
        ticket.put("sessionId", sessionId);
        ticket.put("postId", postId);
        ticket.put("replyToId", replyToId);
        ticket.put("fileName", safeFileName);
        ticket.put("caption", caption);
        ticket.put("contentType", policyData.fields().get("Content-Type"));

        saveUploadTicket(ticketId, ticket);
        return policyData;
    }

    public String getDownloadUrl(Long userId, String objectName) {
        validateAndAuthorizeObjects(userId, Collections.singletonList(objectName));
        return storageUploader.getDownloadUrl(objectName);
    }

    public Map<String, String> getBatchDownloadUrls(Long userId, List<String> objectNames) {
        List<String> uniqueKeys = new ArrayList<>(new LinkedHashSet<>(objectNames));
        if (uniqueKeys.size() > MAX_BATCH_LIMIT) {
            throw AppException.payloadTooLarge(
                    "The number of objects exceeds the allowed limit (" + MAX_BATCH_LIMIT + ")"
            );
        }

        validateAndAuthorizeObjects(userId, uniqueKeys);
        return storageUploader.getBatchDownloadUrls(uniqueKeys);
    }

    private void validateAndAuthorizeObjects(Long userId, List<String> objectNames) {
        Set<Long> channelIds = new LinkedHashSet<>();
        Set<Long> postIds = new LinkedHashSet<>();
        Set<Long> sessionIds = new LinkedHashSet<>();

        for (String objectName : objectNames) {
            if (objectName == null || objectName.isBlank()
                    || objectName.startsWith("/")
                    || objectName.contains("..")
                    || objectName.contains("\\")) {
                throw AppException.badRequest("Invalid objectName");
            }

            String[] parts = objectName.split("/", 3);
            if (parts.length < 3 || parts[2].isBlank()) {
                throw AppException.badRequest("Invalid private object path");
            }

            String scopeType = parts[0];
            long scopeId;
            try {
                scopeId = Long.parseLong(parts[1]);
            } catch (NumberFormatException e) {
                throw AppException.badRequest("Invalid scope ID in object path");
            }

            switch (scopeType) {
                case "channels" -> channelIds.add(scopeId);
                case "posts" -> postIds.add(scopeId);
                case "sessions" -> sessionIds.add(scopeId);
                default -> throw AppException.badRequest("Unauthorized private object prefix: " + scopeType);
            }
        }

        accessGuard.requireBatchResourceAccess(userId, channelIds, postIds, sessionIds);
    }

    private String sanitizeFileName(String rawFileName) {
        if (rawFileName == null || rawFileName.isBlank()) {
            throw AppException.badRequest("fileName is required");
        }
        String normalized = rawFileName.trim().replace("\\", "/");
        int lastSlash = normalized.lastIndexOf('/');
        if (lastSlash >= 0) {
            normalized = normalized.substring(lastSlash + 1);
        }
        if (normalized.isBlank() || normalized.equals(".") || normalized.equals("..")) {
            throw AppException.badRequest("Invalid fileName");
        }

        String cleaned = normalized.replaceAll("[^A-Za-z0-9._-]", "_")
                .replaceAll("\\.{2,}", ".");

        if (cleaned.isBlank() || cleaned.equals(".")) {
            throw AppException.badRequest("Invalid fileName");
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
