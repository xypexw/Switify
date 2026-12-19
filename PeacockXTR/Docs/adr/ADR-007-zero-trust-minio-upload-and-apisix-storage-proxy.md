# ADR-007: Zero-Trust MinIO Direct Upload, Authenticated Webhook & APISIX Storage Proxy

- **Status:** Accepted
- **Date:** 2026-11-29
- **Components:** `dto/response/UploadPolicyResponse.java`, `infrastructure/storage/PublicStorageUploader.java`, `infrastructure/storage/PrivateStorageUploader.java`, `controller/PublicStorageController.java`, `controller/PrivateStorageController.java`, `controller/MinioWebhookController.java`, `service/storage/MinioWebhookService.java`, `configuration/MinioConfig.java`, `Sparkle/deployment/apisix/apisix.yaml`, `Sparkle/deployment/docker-compose.yml`

---

## Context

Direct-to-object-storage uploads offload large binary payloads from Spring Boot and APISIX. However, exposing presigned upload/download/delete endpoints naively introduces severe security and reliability bugs:
1. Letting clients supply arbitrary `objectName`s or invoke persistence endpoints (`POST /api/auth/setting-avatar`, `POST /api/v1/teams/{teamId}/emojis`) allows overwriting system assets, spoofing nonexistent files, or deleting other users' objects (`delete-url`).
2. Routing `/api/*` directly through APISIX bypasses BFF authorization headers (`X-User-Role`, `X-Membership-Id`).
3. Signing MinIO URLs with internal container hostnames (`http://minio:9000`) causes external clients (and Cloudflare quick tunnels) to either fail DNS resolution or hit `SignatureDoesNotMatch` when the `Host` header changes across reverse proxies.
4. Accepting unauthenticated MinIO webhooks with an open `default -> deleteObject` branch risks deleting seeded public assets and opens `/api/minio/webhook` to forged payloads.

---

## Decision

### 1. Zero-Trust Server-Issued Keys + Redis Upload Tickets
- Clients **never** specify raw storage paths (`objectKey`) or trigger DB writes directly for uploaded assets.
- `POST /api/v1/public-storage/upload-policy` and `POST /api/v1/private-storage/upload-policy` verify identity (`X-User-Id`) and active team/channel/post/session write permissions centrally via `AccessGuard` (`requireActiveCaller`, `requireTeamWriter`, `requireChannelAccess`, `requirePostAccess`, `requireSessionParticipant`), generate a random `ticketId` (UUID) and scoped `objectKey`, and store a single-use JSON ticket in `RedisKey.UPLOAD_TICKET` (`peacockxt:upload:ticket:{ticketId}`).
- Both `PublicStorageUploader` and `PrivateStorageUploader` return a standard S3 **`UploadPolicyResponse(uploadUrl, fields)`** DTO — separating the target endpoint (`uploadUrl`) from the signed S3 `PostPolicy` form fields (`fields`) so clients can submit every entry in `fields` verbatim as `multipart/form-data` without triggering MinIO `403 Extra input fields`.
- Both uploaders enforce **exact equality** conditions in `PostPolicy`:
  - `key` (`avatars/{userId}/{uuid}.webp`, `emojis/{teamId}/{uuid}.webp`, `channels/{channelId}/{uuid}_{safeFileName}`, `sessions/{sessionId}/{uuid}_{safeFileName}`, or `posts/{postId}/{uuid}_{safeFileName}`)
  - `Content-Type` (strictly `image/webp` for public bucket; strict MIME syntax regex `type/subtype`, leading-semicolon stripping at index `>= 0`, and XSS/XML/`+xml` denylist for private bucket)
  - `x-amz-meta-type` (`USER_AVATAR`, `SERVER_EMOJI`, `MESSAGE_FILE`, `DM_FILE`, `COMMENT_FILE`)
  - `x-amz-meta-ticket` (`ticketId`)
  - `content-length-range` (`5 MB` avatar, `1 MB` emoji, `50 MB` private attachment)
- `PrivateStorageController` validates `replyToId` upfront for `MESSAGE_FILE` (same channel via `MessageProvider`), `DM_FILE` (same session, non-deleted via `DirectMessageProvider`), and `COMMENT_FILE` (same post, non-deleted via `CommentProvider`) to close file-upload IDOR bypasses, and collapses consecutive dots (`\.{2,}` -> `.`) in `sanitizeFileName` so benign names like `draft..final.pdf` pass download path checks cleanly.
- `PublicStorageUploader.getDownloadUrl` strips all leading slashes (`^/+`) and rejects blank, `..`, `\`, slash-only (`///`), and internal double-slash (`//`) paths.
- **Public Bucket REST Write Removal:** `POST /api/auth/setting-avatar` (`AuthController`), `POST /api/v1/teams/{teamId}/emojis` (`EmojiController`), and both `GET /delete-url` endpoints are removed. Only MinIO webhooks commit uploads; backend services delete superseded/deleted objects internally via `PublicStorageUploader.deleteObject(...)`.

### 2. Authenticated Webhook Commit, Idempotent Retry & Compensation Cleanup
- MinIO sends `MINIO_NOTIFY_WEBHOOK_AUTH_TOKEN_backend_api="Bearer ${MINIO_WEBHOOK_SECRET}"` on `s3:ObjectCreated:*` events to internal `http://peacock-app:8080/api/minio/webhook`.
- `MinioWebhookController` verifies the `Authorization` header with constant-time `MessageDigest.isEqual(...)` (returning `401 Unauthorized` otherwise).
- `MinioWebhookService`:
  - Gracefully skips records with malformed percent-encoding in `s3.object.key` (catching `IllegalArgumentException` from `URLDecoder.decode`) instead of failing the batch with HTTP `500`.
  - Atomically consumes `UPLOAD_TICKET` via `getAndDelete`, verifies `(bucket, objectKey, type)` equality (case-insensitive metadata extraction), and records a 24-hour committed marker (`{UPLOAD_TICKET_KEY}:committed = "{bucket}/{objectKey}"`) **before** dispatching to domain services (`AvatarService`, `EmojiService`, `CreateMessageService`, `CreateDirectMessageService`, `CreateCommentService`).
  - **Idempotent At-Least-Once Retries:** If a duplicate/retried webhook arrives after `GETDEL` consumed the ticket, `MinioWebhookService` checks `{UPLOAD_TICKET_KEY}:committed`; if it matches `"{bucket}/{objectKey}"`, the duplicate delivery is safely ignored without deleting the committed MinIO object.
  - **Compensation Cleanup:** If a ticket is missing/tampered (and not committed) or downstream persistence throws (after rolling back the committed marker), `MinioWebhookService` deletes the MinIO object.
- `minio-init` seeds `/seeds/public_bucket` **before** calling `mc event add` on both `peacock-bucket-public` and `peacock-bucket-private`.

### 3. APISIX Hardening & S3 Signature V4 Proxy (`apisix.yaml`)
- **Route 0 (`deny-internal-route`, priority 100):** Blocks `/api/minio/*`, `/actuator/*`, `/swagger-ui/*`, `/v3/api-docs/*` with `403`.
- **Route 4 (`protected-app-route`, priority 4):** Replaces `/api/*` with strict whitelist `/api/v1/public-storage/*`, `/api/v1/private-storage/*`, `/api/v1/ws-ticket`, and strips `X-User-Role`.
- **Routes 5 & 6 (`minio-public-bucket-route`, `minio-private-bucket-route`, priority 6):** Proxy `/peacock-bucket-public/*` and `/peacock-bucket-private/*` (allowing only `GET`, `HEAD`, `POST`, `OPTIONS`; blocking `PUT`, `DELETE`) to `minio-upstream` (`pass_host: rewrite`, `upstream_host: minio:9000`).
- `MinioConfig` pins `.region("us-east-1")` so all presigned URLs and PostPolicies sign offline with zero HTTP calls, and `minio.public-base-url` (empty by default for relative `/peacock-bucket-...` paths) works across both localhost and Cloudflare tunnels.

---

## Invariants

- Never expose `/api/minio/*` or MinIO ports `9000`/`9001` directly outside Docker host loopback.
- Always require `getDownloadUrl` and `batch-download-urls` in `PrivateStorageController` to enforce channel/session/post read permissions via `AccessGuard` against `X-User-Id` (`X-Membership-Id` is optional/ignored; `MAX_BATCH_LIMIT = 100`).
- Never re-enable arbitrary client `objectKey` updates or client-side `delete-url` endpoints.
