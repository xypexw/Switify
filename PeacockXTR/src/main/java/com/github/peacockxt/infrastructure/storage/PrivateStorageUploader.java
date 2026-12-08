package com.github.peacockxt.infrastructure.storage;

import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.PostPolicy;
import io.minio.RemoveObjectArgs;
import io.minio.http.Method;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Component
@Slf4j
public class PrivateStorageUploader {

    private static final String CONTENT_TYPE_FIELD = "Content-Type";
    private static final String OBJECT_KEY_FIELD = "key";
    private static final String META_TYPE_FIELD = "x-amz-meta-type";
    private static final String META_TICKET_FIELD = "x-amz-meta-ticket";

    private static final int POLICY_EXPIRATION_MINUTES = 10;
    private static final int DOWNLOAD_URL_EXPIRATION_MINUTES = 10;

    private static final long MIN_FILE_SIZE = 1L;
    private static final long MAX_FILE_SIZE = 50L * 1024 * 1024; // 50 MB

    private static final Pattern MIME_TYPE_PATTERN =
            Pattern.compile("^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$");

    private static final Set<String> BLOCKED_CONTENT_TYPES = Set.of(
            "text/html",
            "application/xhtml+xml",
            "image/svg+xml",
            "application/javascript",
            "text/javascript",
            "application/x-javascript",
            "text/ecmascript",
            "application/ecmascript",
            "application/xml", // Block XML payloads that can execute scripts via XHTML namespaces
            "text/xml"
    );

    private final MinioClient minioClient;

    @Getter
    @Value("${minio.private.bucket-name}")
    private String bucketName;

    @Value("${minio.endpoint}")
    private String minioEndpoint;

    @Value("${minio.public-base-url:}")
    private String publicBaseUrl;

    public PrivateStorageUploader(MinioClient minioClient) {
        this.minioClient = minioClient;
    }

    /**
     * Generates a batch of presigned GET URLs sequentially (local HMAC signing; avoids common ForkJoinPool).
     */
    public Map<String, String> getBatchDownloadUrls(List<String> objectNames) {
        if (objectNames == null || objectNames.isEmpty()) {
            return Collections.emptyMap();
        }

        Map<String, String> resultMap = new LinkedHashMap<>(objectNames.size());
        for (String objectName : objectNames) {
            if (objectName == null || objectName.isBlank()) {
                continue;
            }
            try {
                resultMap.put(objectName, getDownloadUrl(objectName));
            } catch (Exception e) {
                log.warn("Failed to generate download URL for [{}]: {}", objectName, e.getMessage());
                resultMap.put(objectName, "");
            }
        }
        return resultMap;
    }

    /**
     * Generates a locked PostPolicy formData payload for private attachments (max 50 MB).
     */
    public UploadPolicyResponse getUploadPolicy(String objectKey, String metaType, String ticketId, String contentType) {
        String normalizedContentType = validateAndNormalizeContentType(contentType);
        try {
            PostPolicy policy = buildUploadPolicy(objectKey, metaType, ticketId, normalizedContentType);
            Map<String, String> fields = new LinkedHashMap<>(minioClient.getPresignedPostFormData(policy));
            fields.put(OBJECT_KEY_FIELD, objectKey);
            fields.put(CONTENT_TYPE_FIELD, normalizedContentType);
            fields.put(META_TYPE_FIELD, metaType);
            fields.put(META_TICKET_FIELD, ticketId);
            String uploadUrl = normalizeBaseUrl(publicBaseUrl) + "/" + bucketName;
            return new UploadPolicyResponse(uploadUrl, fields);
        } catch (Exception exception) {
            throw new RuntimeException("Failed to generate private upload policy: " + exception.getMessage(), exception);
        }
    }

    private String validateAndNormalizeContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            throw new BusinessLogicException("contentType is required");
        }
        String normalized = contentType.trim().toLowerCase(Locale.ROOT);
        // Strip parameters starting at index >= 0 so leading-semicolon values like ";text/html" collapse to "" and fail validation
        int semicolonIdx = normalized.indexOf(';');
        if (semicolonIdx >= 0) {
            normalized = normalized.substring(0, semicolonIdx).trim();
        }

        // Enforce strict MIME syntax (type/subtype) and block all +xml variants (Office docx/xlsx do not end with +xml)
        if (!MIME_TYPE_PATTERN.matcher(normalized).matches()
                || BLOCKED_CONTENT_TYPES.contains(normalized)
                || normalized.endsWith("+xml")) {
            throw new BusinessLogicException("Content-Type is invalid or blocked for security reasons: " + contentType);
        }
        return normalized;
    }

    private PostPolicy buildUploadPolicy(String objectKey, String metaType, String ticketId, String contentType) {
        ZonedDateTime expiration = ZonedDateTime.now().plusMinutes(POLICY_EXPIRATION_MINUTES);
        PostPolicy policy = new PostPolicy(bucketName, expiration);
        policy.addEqualsCondition(OBJECT_KEY_FIELD, objectKey);
        policy.addEqualsCondition(CONTENT_TYPE_FIELD, contentType);
        policy.addEqualsCondition(META_TYPE_FIELD, metaType);
        policy.addEqualsCondition(META_TICKET_FIELD, ticketId);
        policy.addContentLengthRangeCondition(MIN_FILE_SIZE, MAX_FILE_SIZE);
        return policy;
    }

    /**
     * Generates a temporary presigned GET URL routed via APISIX (/peacock-bucket-private/...).
     * Expires after 10 minutes.
     */
    public String getDownloadUrl(String objectName) {
        try {
            String rawUrl = minioClient.getPresignedObjectUrl(
                    GetPresignedObjectUrlArgs.builder()
                            .method(Method.GET)
                            .bucket(bucketName)
                            .object(objectName)
                            .expiry(DOWNLOAD_URL_EXPIRATION_MINUTES, TimeUnit.MINUTES)
                            .build()
            );
            return rewriteToPublicBaseUrl(rawUrl);
        } catch (Exception exception) {
            throw new RuntimeException("Failed to generate download URL: " + exception.getMessage(), exception);
        }
    }

    /**
     * Internal backend-only cleanup for rejected or orphaned private uploads.
     */
    public void deleteObject(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        try {
            minioClient.removeObject(
                    RemoveObjectArgs.builder()
                            .bucket(bucketName)
                            .object(objectKey)
                            .build()
            );
            log.debug("Deleted object from private bucket [{}]: {}", bucketName, objectKey);
        } catch (Exception e) {
            log.warn("Failed to delete object [{}] from private bucket [{}]: {}", objectKey, bucketName, e.getMessage());
        }
    }

    private String rewriteToPublicBaseUrl(String rawUrl) {
        String internalBase = normalizeBaseUrl(minioEndpoint);
        String targetBase = normalizeBaseUrl(publicBaseUrl);
        if (!internalBase.isEmpty() && rawUrl.startsWith(internalBase)) {
            return targetBase + rawUrl.substring(internalBase.length());
        }
        return rawUrl;
    }

    private static String normalizeBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "";
        }
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
