package com.github.peacockxt.infrastructure.storage;

import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import io.minio.MinioClient;
import io.minio.PostPolicy;
import io.minio.RemoveObjectArgs;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
@Slf4j
public class PublicStorageUploader {

    public static final String ALLOWED_CONTENT_TYPE = "image/webp";
    public static final long AVATAR_MAX_FILE_SIZE = 5L * 1024 * 1024; // 5 MB
    public static final long EMOJI_MAX_FILE_SIZE = 1024L * 1024;      // 1 MB

    private static final String CONTENT_TYPE_FIELD = "Content-Type";
    private static final String OBJECT_KEY_FIELD = "key";
    private static final String META_TYPE_FIELD = "x-amz-meta-type";
    private static final String META_TICKET_FIELD = "x-amz-meta-ticket";
    private static final int POLICY_EXPIRATION_MINUTES = 30;
    private static final long MIN_FILE_SIZE = 1L;

    private final MinioClient minioClient;

    @Getter
    @Value("${minio.public.bucket-name}")
    private String bucketName;

    @Value("${minio.public-base-url:}")
    private String publicBaseUrl;

    public PublicStorageUploader(MinioClient minioClient) {
        this.minioClient = minioClient;
    }

    /**
     * Generates a strictly locked PostPolicy formData payload for WebP uploads to the public bucket.
     */
    public UploadPolicyResponse getUploadPolicy(String objectKey, String metaType, String ticketId, long maxFileSize) {
        try {
            PostPolicy policy = buildUploadPolicy(objectKey, metaType, ticketId, maxFileSize);
            Map<String, String> fields = new LinkedHashMap<>(minioClient.getPresignedPostFormData(policy));
            fields.put(OBJECT_KEY_FIELD, objectKey);
            fields.put(CONTENT_TYPE_FIELD, ALLOWED_CONTENT_TYPE);
            fields.put(META_TYPE_FIELD, metaType);
            fields.put(META_TICKET_FIELD, ticketId);
            // [FIX BUG 1 - S3 Best Practice] Không nhét uploadUrl vào map fields đã ký
            // để client gửi nguyên map fields lên MinIO không bị 403 Extra input fields.
            String uploadUrl = normalizeBaseUrl(publicBaseUrl) + "/" + bucketName;
            return new UploadPolicyResponse(uploadUrl, fields);

        } catch (Exception exception) {
            throw new RuntimeException("Failed to generate public upload policy: " + exception.getMessage(), exception);
        }
    }

    private PostPolicy buildUploadPolicy(String objectKey, String metaType, String ticketId, long maxFileSize) {
        ZonedDateTime expiration = ZonedDateTime.now().plusMinutes(POLICY_EXPIRATION_MINUTES);
        PostPolicy policy = new PostPolicy(bucketName, expiration);
        policy.addEqualsCondition(OBJECT_KEY_FIELD, objectKey);
        policy.addEqualsCondition(CONTENT_TYPE_FIELD, ALLOWED_CONTENT_TYPE);
        policy.addEqualsCondition(META_TYPE_FIELD, metaType);
        policy.addEqualsCondition(META_TICKET_FIELD, ticketId);
        policy.addContentLengthRangeCondition(MIN_FILE_SIZE, maxFileSize);
        return policy;
    }

    /**
     * Returns a stable public URL routed via APISIX (no 1-hour presigned expiration).
     */
    public String getDownloadUrl(String objectName) {
        if (objectName == null || objectName.isBlank() || objectName.contains("..") || objectName.contains("\\")) {
            throw new BusinessLogicException("Invalid objectName");
        }
        // [FIX BUG 2] Gọt sạch mọi dấu '/' ở đầu (vd: "///a.webp" -> "a.webp")
        // thay vì chỉ cắt đúng 1 ký tự như trước.
        String cleanKey = objectName.trim().replaceFirst("^/+", "");

        // Chặn trường hợp toàn dấu '/' ("///") hoặc chứa "//" lặp giữa đường dẫn ("a//b.webp")
        if (cleanKey.isBlank() || cleanKey.contains("//")) {
            throw new BusinessLogicException("Invalid objectName");
        }
        return normalizeBaseUrl(publicBaseUrl) + "/" + bucketName + "/" + cleanKey;
    }

    /**
     * Internal backend-only cleanup for superseded or deleted public assets.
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
            log.debug("Deleted object from public bucket [{}]: {}", bucketName, objectKey);
        } catch (Exception e) {
            log.warn("Failed to delete object [{}] from public bucket [{}]: {}", objectKey, bucketName, e.getMessage());
        }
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
