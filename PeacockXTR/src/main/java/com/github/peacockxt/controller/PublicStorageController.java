package com.github.peacockxt.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.storage.PublicStorageUploader;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import com.github.peacockxt.repository.implementation.CustomEmojiRepository;
import com.github.peacockxt.service.provider.MembershipProvider;
import com.github.peacockxt.service.provider.TeamProvider;
import com.github.peacockxt.service.provider.UserProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/v1/public-storage")
@RequiredArgsConstructor
public class PublicStorageController {

    private static final String TYPE_USER_AVATAR = "USER_AVATAR";
    private static final String TYPE_SERVER_EMOJI = "SERVER_EMOJI";
    private static final Duration TICKET_TTL = Duration.ofMinutes(35);
    private static final Pattern EMOJI_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final PublicStorageUploader storageUploader;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final UserProvider userProvider;
    private final TeamProvider teamProvider;
    private final MembershipProvider membershipProvider;
    private final CustomEmojiRepository customEmojiRepository;

    public record PublicUploadPolicyRequest(
            String type,
            Long teamId,
            String emojiName
    ) {}

    /**
     * Issues a locked WebP PostPolicy + formData bound to a single-use server upload ticket in Redis.
     * Upon successful upload to MinIO, the authenticated webhook commits the DB/Cache change.
     */
    @PostMapping("/upload-policy")
    public ResponseEntity<UploadPolicyResponse> getUploadPolicy(
            @RequestHeader("X-User-Id") Long userId,
            @RequestBody PublicUploadPolicyRequest request
    ) {
        if (request == null || request.type() == null || request.type().isBlank()) {
            throw new BusinessLogicException("Upload type is required");
        }
        if (!userProvider.hasUser(userId)) {
            throw new BusinessLogicException("User does not exist");
        }

        String normalizedType = request.type().trim().toUpperCase(Locale.ROOT);
        String ticketId = UUID.randomUUID().toString();
        String fileUuid = UUID.randomUUID().toString();

        String objectKey;
        long maxFileSize;
        Long teamId = null;
        String emojiName = null;

        switch (normalizedType) {
            case TYPE_USER_AVATAR -> {
                objectKey = "avatars/" + userId + "/" + fileUuid + ".webp";
                maxFileSize = PublicStorageUploader.AVATAR_MAX_FILE_SIZE;
            }
            case TYPE_SERVER_EMOJI -> {
                teamId = request.teamId();
                emojiName = request.emojiName() != null ? request.emojiName().trim() : null;
                if (teamId == null || emojiName == null || !EMOJI_NAME_PATTERN.matcher(emojiName).matches()) {
                    throw new BusinessLogicException("Valid teamId and emojiName (1-64 chars: A-Z, a-z, 0-9, _, -) are required");
                }
                if (!teamProvider.hasTeam(teamId)) {
                    throw new BusinessLogicException("Team does not exist");
                }
                CacheMembership membership = membershipProvider.getMembershipByUserAndTeam(userId, teamId);
                if (membership == null || "READER".equals(membership.getRole())) {
                    throw new BusinessLogicException("User does not have permission to upload emojis to this team");
                }
                if (customEmojiRepository.getCustomEmojiByTeamIdAndEmojiName(teamId, emojiName) != null) {
                    throw new BusinessLogicException("Emoji name already exists in this team");
                }
                objectKey = "emojis/" + teamId + "/" + fileUuid + ".webp";
                maxFileSize = PublicStorageUploader.EMOJI_MAX_FILE_SIZE;
            }
            default -> throw new BusinessLogicException("Unsupported public upload type: " + request.type());
        }

        // Sign PostPolicy before saving ticket so signing errors leave zero orphan tickets in Redis.
        UploadPolicyResponse policyData = storageUploader.getUploadPolicy(objectKey, normalizedType, ticketId, maxFileSize);

        Map<String, Object> ticket = new LinkedHashMap<>();
        ticket.put("ticketId", ticketId);
        ticket.put("bucket", storageUploader.getBucketName());
        ticket.put("objectKey", objectKey);
        ticket.put("type", normalizedType);
        ticket.put("userId", userId);
        ticket.put("teamId", teamId);
        ticket.put("emojiName", emojiName);
        ticket.put("contentType", PublicStorageUploader.ALLOWED_CONTENT_TYPE);
        saveUploadTicket(ticketId, ticket);
        return ResponseEntity.ok(policyData);
    }

    /**
     * Returns the public bucket URL routed via APISIX.
     */
    @GetMapping("/download-url")
    public ResponseEntity<Map<String, String>> getDownloadUrl(@RequestParam String objectName) {
        String downloadUrl = storageUploader.getDownloadUrl(objectName);
        return ResponseEntity.ok(Map.of("url", downloadUrl));
    }

    private void saveUploadTicket(String ticketId, Map<String, Object> ticket) {
        try {
            String json = objectMapper.writeValueAsString(ticket);
            stringRedisTemplate.opsForValue().set(RedisKey.UPLOAD_TICKET.build(ticketId), json, TICKET_TTL);
        } catch (Exception e) {
            throw new RuntimeException("Failed to persist public upload ticket: " + e.getMessage(), e);
        }
    }
}
