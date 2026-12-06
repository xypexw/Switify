package com.github.peacockxt.dto.response;
import java.util.Map;

/**
 * Đại diện cho response của S3 Presigned POST.
 * <p>
 * Tách riêng đích upload ({@code uploadUrl}) khỏi tập hợp các trường dữ liệu ({@code fields})
 * đã được ký trong {@code PostPolicy}, cho phép client gửi trực tiếp toàn bộ form fields lên S3.
 *
 * <p>Ví dụ cấu trúc JSON trả về:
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
