package com.github.peacockxt.dto.response;
import java.util.Map;

/**
 * Standard S3 Presigned POST upload policy response.
 * <p>
 * Separates the target endpoint ({@code uploadUrl}) from the signed S3 {@code PostPolicy}
 * form fields ({@code fields}) so clients can forward all entries in {@code fields} verbatim
 * as {@code multipart/form-data} directly to S3/MinIO without triggering {@code 403 Extra input fields}.
 *
 * <p>Example JSON payload:
 * <pre>{@code
 * {
 *   "uploadUrl": "/peacock-bucket-public",
 *   "fields": {
 *     "key": "avatars/7650000000001/uuid.webp",
 *     "Content-Type": "image/webp",
 *     "x-amz-meta-type": "USER_AVATAR",
 *     "x-amz-meta-ticket": "...",
 *     "policy": "...",
 *     "x-amz-signature": "..."
 *   }
 * }
 * }</pre>
 */

public record UploadPolicyResponse(
        String uploadUrl,
        Map<String, String> fields
) {}
