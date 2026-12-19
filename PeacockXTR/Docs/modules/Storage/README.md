# Module: Object Storage & MinIO Webhook (`storage`)

> **Scope:** Zero-Trust direct browser/mobile uploads to MinIO (Silo) using locked `PostPolicy` signatures, single-use Redis upload tickets, authenticated MinIO PutObject webhook persistence, internal old-asset cleanup, and IDOR-protected private downloads.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controllers | `controller/PublicStorageController.java`, `controller/PrivateStorageController.java` | Issuing locked `PostPolicy` + upload ticket; serving public/presigned-GET download URLs |
| Webhook Ctrl | `controller/MinioWebhookController.java` | Constant-time `Bearer` secret authentication on `POST /api/minio/webhook` |
| Webhook Service | `service/storage/MinioWebhookService.java` | Atomic `GETDEL` ticket verification, 24h committed-marker idempotent retry guard, malformed percent-encoding handling, domain service dispatch, junk/failed-upload cleanup |
| DTOs | `dto/response/UploadPolicyResponse.java`, `dto/request/BatchDownloadRequest.java` | Standard S3 Presigned POST response (`{ uploadUrl, fields }`) & batch download request |
| Uploaders | `infrastructure/storage/PublicStorageUploader.java`, `PrivateStorageUploader.java` | Local HMAC-SHA256 `PostPolicy` generation, presigned GET rewriting, internal `removeObject` |
| Domain Cleanup | `service/storage/AvatarService.java`, `service/storage/EmojiService.java` | Evicts cache & deletes superseded `avatars/{userId}/*` or `emojis/{teamId}/*` files after commit |
| Config | `configuration/MinioConfig.java`, `Sparkle/deployment/apisix/apisix.yaml`, `docker-compose.yml` | Pinning region `us-east-1`, APISIX bucket proxy (`pass_host: rewrite`), webhook token |
| Constants | `infrastructure/constants/RedisKey.java` | `UPLOAD_TICKET("peacockxt:upload:ticket:%s", DataType.VALUE, 35m)` |

---

## 2. Bucket Isolation & Upload Constraints

| Bucket | Route Prefix (APISIX) | Allowed Types | Allowed MIME | Max Size | Download Mechanism |
| :--- | :--- | :--- | :--- | :---: | :--- |
| `peacock-bucket-public` | `/peacock-bucket-public/*` | `USER_AVATAR`, `SERVER_EMOJI` | **Strictly `image/webp` only** | `5 MB` (avatar), `1 MB` (emoji) | Stable public URL (anonymous download) |
| `peacock-bucket-private` | `/peacock-bucket-private/*` | `MESSAGE_FILE`, `DM_FILE`, `COMMENT_FILE` | Any safe non-XSS/non-XML MIME *(strict `type/subtype` regex; blocks HTML, JS, SVG, XML, and all `+xml` variants)* | `50 MB` | IDOR-checked temporary Presigned `GET` (10 min) |

---

## 3. REST API Contract

### 3.1 Public Storage (`/api/v1/public-storage`)

| Method | Path | Headers | Request / Query | Response |
| :--- | :--- | :--- | :--- | :--- |
| `POST` | `/api/v1/public-storage/upload-policy` | `X-User-Id` | `{ "type": "USER_AVATAR" \| "SERVER_EMOJI", "teamId"?, "emojiName"? }` | `200 OK` -> `UploadPolicyResponse` (`{ "uploadUrl": "/peacock-bucket-public", "fields": { ...signed S3 PostPolicy fields } }`) |
| `GET` | `/api/v1/public-storage/download-url` | — *(anonymous/public)* | `?objectName=avatars/123/uuid.webp` | `200 OK` -> `{ "url": "/peacock-bucket-public/..." }` |

### 3.2 Private Storage (`/api/v1/private-storage`)

| Method | Path | Headers | Request / Query | Response |
| :--- | :--- | :--- | :--- | :--- |
| `POST` | `/api/v1/private-storage/upload-policy` | `X-User-Id` *(optional `X-Membership-Id` ignored)* | `{ "type": "MESSAGE_FILE" \| "DM_FILE" \| "COMMENT_FILE", "fileName", "contentType", "channelId"?, "sessionId"?, "postId"?, "replyToId"?, "caption"? }` | `200 OK` -> `UploadPolicyResponse` (`{ "uploadUrl": "/peacock-bucket-private", "fields": { ...signed S3 PostPolicy fields } }`) |
| `GET` | `/api/v1/private-storage/download-url` | `X-User-Id` *(optional `X-Membership-Id` ignored)* | `?objectName=channels/10/uuid_reportX.pdf` | `200 OK` -> `{ "url": "/peacock-bucket-private/...?X-Amz-..." }` |
| `POST` | `/api/v1/private-storage/batch-download-urls` | `X-User-Id` *(optional `X-Membership-Id` ignored)* | `BatchDownloadRequest(objectNames)` (max **100** unique keys; `> 100` -> `413 PAYLOAD_TOO_LARGE`) | `200 OK` -> `Map<objectName, presignedUrl>` |

### 3.3 Internal Webhook (`/api/minio/webhook`)
- **Gateway Access:** Blocked (`403`) at APISIX Route 0 (`deny-internal-route`); reachable only internally by `minio:9000` -> `http://peacock-app:8080/api/minio/webhook`.
- **Auth:** Requires `Authorization: Bearer ${MINIO_WEBHOOK_SECRET}` verified in constant time.

---

## 4. Zero-Trust End-to-End Flow

```mermaid
sequenceDiagram
    participant C as Client
    participant A as APISIX (Port 9080)
    participant S as StorageController
    participant R as Redis (UPLOAD_TICKET)
    participant M as MinIO (Silo :9000)
    participant W as MinioWebhookService
    participant D as Domain Services -> MySQL/Redis/RabbitMQ

    C->>A: POST /api/v1/{public|private}-storage/upload-policy (+ Bearer JWT)
    A->>S: Inject X-User-Id (strip X-User-Role)
    S->>S: Check AccessGuard + issue UUID ticketId & scoped objectKey
    S->>R: SET peacockxt:upload:ticket:{ticketId} (TTL 15m/35m)
    S-->>C: Return UploadPolicyResponse { uploadUrl, fields: { key, Content-Type, x-amz-meta-type, x-amz-meta-ticket, policy, x-amz-signature, ... } }
    C->>A: POST {uploadUrl} (multipart/form-data: all fields verbatim + file)
    A->>M: Proxy (pass_host: rewrite -> minio:9000)
    Note over M: MinIO rejects any tampered key/ticket/type/MIME/size with 403
    M-->>C: 204 No Content
    M->>W: Internal POST /api/minio/webhook (+ Bearer secret)
    W->>R: Atomic GETDEL peacockxt:upload:ticket:{ticketId}
    alt Missing ticket
        W->>R: Check peacockxt:upload:ticket:{ticketId}:committed
        alt Matches actualBucket/objectKey (duplicate webhook retry)
            W-->>M: Ignore idempotently (preserve committed object)
        else Invalid / expired / tampered
            W->>M: removeObject(actualBucket, objectKey)
        end
    else Valid ticket & (bucket, key, type) match
        W->>R: SET peacockxt:upload:ticket:{ticketId}:committed = "{bucket}/{key}" (TTL 24h)
        W->>D: Update MySQL + Redis Cache + RabbitMQ/WS push
        alt Downstream domain failure
            W->>R: DEL committed marker
            W->>M: removeObject(actualBucket, objectKey)
        end
    end
```

---

## 5. Private Attachment `content` Format in MySQL (`TEXT`)

When MinIO fires the webhook for `MESSAGE_FILE`, `DM_FILE`, or `COMMENT_FILE`, `MinioWebhookService.buildFileContentJson` serializes a JSON string matching the client's structured `content` contract and stores it directly inside the `message.content`, `direct_message.content`, or `comment.content` MySQL `TEXT` column:

- **Logical JSON schema stored in `content`:**
  ```json
  {
    "type": "pdf",
    "contentPayload": "reportX.pdf",
    "fileKey": "channels/7650002000001/9b1deb4d_reportX.pdf",
    "fileName": "reportX.pdf",
    "mimeType": "application/pdf",
    "fileSize": 245812
  }
  ```
- **Resolved `type` values:** `"pdf"` (`application/pdf`), `"image"` (`image/*`), `"video"` (`video/*`), `"audio"` (`audio/*`), or `"file"` (fallback).
- **`contentPayload`:** Uses `caption` if provided by the user in `PrivateUploadPolicyRequest`, otherwise defaults to the sanitized `fileName` (e.g. `"reportX.pdf"`).
- **In SQL dumps (`Database.sql`),** the JSON string column is escaped as:
  `'{\"type\":\"pdf\",\"contentPayload\":\"reportX.pdf\",\"fileKey\":\"...\",\"fileName\":\"reportX.pdf\",\"mimeType\":\"application/pdf\",\"fileSize\":245812}'`

---

## 6. Validation, Download Authorization, Idempotency & Cleanup Guarantees

- **Private Upload Policy Validation (`PrivateStorageController` & `PrivateStorageUploader`):**
  - **MIME Security:** Strips parameters starting at index `>= 0` (so leading-semicolon smuggling like `";text/html"` becomes `""` and fails), enforces strict `^[a-z0-9][a-z0-9!#$&^_.+-]*/[a-z0-9][a-z0-9!#$&^_.+-]*$` syntax, and blocks `text/html`, `application/xhtml+xml`, `image/svg+xml`, JavaScript/ECMAScript types, `application/xml`, `text/xml`, and any subtype ending with `+xml`.
  - **Upfront `replyToId` IDOR Checks:** `MESSAGE_FILE` verifies `replyToId` belongs to the same `channelId` (`MessageProvider`, `404`); `DM_FILE` verifies `replyToId` belongs to the same `sessionId` (`DirectMessageProvider`, `404`) and is not `DELETED` (`409`); `COMMENT_FILE` verifies `replyToId` belongs to the same `postId` (`CommentProvider`, `404`) and is not `DELETED` (`409`).
  - **Filename Sanitization:** Replaces unsafe characters with `_` and collapses consecutive dots (`\.{2,}` -> `.`, e.g., `"draft..final.pdf"` -> `"draft.final.pdf"`) so benign filenames never trip the `".."` download guard.
- **Public Download URL Normalization (`PublicStorageUploader.getDownloadUrl`):**
  - Rejects `null`, blank, `".."`, and `"\\"`, strips all leading slashes (`replaceFirst("^/+", "")`, e.g., `"///a.webp"` -> `"a.webp"`), and rejects slash-only (`"///"`) or consecutive internal slashes (`"a//b.webp"`).
- **Private Downloads (`PrivateStorageController.validateCanDownloadObject`):**
  Every `objectName` is parsed into `{scopeType}/{scopeId}/{file}` (rejecting `..`, `\`, leading `/` with `400 VALIDATION_ERROR`) and authorized centrally via `AccessGuard` (`403 FORBIDDEN` for non-members/`PENDING`/`DELETED`/non-participants, `404 NOT_FOUND` for missing/deleted scopes):
  - `channels/{channelId}/...` -> `accessGuard.requireChannelAccess(userId, channelId, null, false)`
  - `sessions/{sessionId}/...` -> `accessGuard.requireSessionParticipant(userId, sessionId)`
  - `posts/{postId}/...` -> `accessGuard.requirePostAccess(userId, postId, null, false)`
- **Webhook Idempotency & Resilience (`MinioWebhookService`):**
  - **Idempotent Retries:** Records `{UPLOAD_TICKET_KEY}:committed = "{bucket}/{objectKey}"` (TTL `24h`) before dispatching to domain services so at-least-once MinIO retries after `GETDEL` do **not** delete already-committed objects (rolled back if domain persistence fails).
  - **Malformed Key Handling:** Catches `IllegalArgumentException` from `URLDecoder.decode` on invalid percent-encoding (e.g., `"100%ZZ.pdf"`) and skips the bad record cleanly instead of failing the batch with HTTP `500`.
- **Old-Object Deletion (`AvatarService`, `EmojiService`):**
  - Updating or deleting a user avatar deletes the previous `avatars/{userId}/*` object from MinIO inside `afterCommit()` (seeded root assets like `default_avatar.webp` are never deleted).
  - Soft-deleting a custom emoji deletes its `emojis/{teamId}/*` object from MinIO inside `afterCommit()` (preserving root seeded icons).
- **Seed Protection:** `minio-init` finishes `mc mirror` on `peacock-bucket-public` *before* registering `mc event add`, and `MinioWebhookService` additionally skips ticketless root-level keys in `peacock-bucket-public`.
