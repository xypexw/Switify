# Module: Comment (`comment`)

> **Scope:** Post-scoped comments with threaded reply hydration, cursor pagination (`limit = 50`), creator-only editing, and hidden soft-deletion (while retaining `"COMMENT HAS BEEN DELETED"` placeholder lookup for reply references).

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/CommentController.java` | `/api/v1/posts/{postId}/comments` endpoints |
| Services | `service/comment/CreateCommentService.java`, `ReadCommentService.java`, `UpdateCommentService.java`, `DeleteCommentService.java` | Use-case flows |
| Access Guard | `security/guard/AccessGuard.java` | `requirePostAccess(userId, postId, expectedTeamId, requireWrite)` — active post/team, `ACTIVE` membership, `READER` write block |
| Pure Provider | `service/provider/CommentProvider.java` | Read-only cached `findById(commentId)` and `toCacheComment` mapper |
| Cache DAO | `infrastructure/cache/CommentRedisDao.java` | `POST_COMMENT_INDEX` ZSET + `COMMENT_DATA` |
| Cache Model | `infrastructure/cache/models/CacheComment.java` | 1:1 flat mirror of `comment` table |
| Repository | `repository/implementation/CommentRepository.java` | `getCommentByCommentIdsByCursorId`, `getCommentByCommentIdIn`, `getCommentByCommentId` |
| Entity | `models/Comment.java` | MySQL `comment` table: `KEY idx_comment_post_id_status (post_id, comment_id, status)` |

---

## 2. REST API Contract

Base path: `/api/v1/posts/{postId}/comments`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/posts/{postId}/comments` | No | `X-User-Id` *(optional `X-Team-Id` sanity-check, optional `X-Membership-Id` ignored)* | `?cursorId={snowflakeId}` (optional) | `200 OK` -> `List<CommentResponse>` (page size `50`) |
| `POST` | `/api/v1/posts/{postId}/comments` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `CreateCommentRequest(content, replyToId)` | `201 Created` |
| `PUT` | `/api/v1/posts/{postId}/comments/{commentId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `UpdateCommentRequest(content)` | `200 OK` |
| `DELETE` | `/api/v1/posts/{postId}/comments/{commentId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | — | `200 OK` |

---

## 3. Redis Keys & Cache Strategy (`CommentRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Cap (`MAX_INDEX_SIZE`) |
| :--- | :--- | :--- | :--- | :---: |
| `POST_COMMENT_INDEX` | `peacockxt:post:{postId}:comment_index` | `ZSET` (`String` `%019d`, `score=0.0`) | `3 days` (+ jitter) | `500` |
| `COMMENT_DATA` | `peacockxt:comment:{commentId}` | `VALUE` (`CacheComment`) | `7 days` (+ jitter) | — |

---

## 4. Authorization & Validation Rules (`AccessGuard` + Local Service Invariants)

*(`policy/CommentPolicy.java` has been removed; parent post/team/membership checks delegate to `AccessGuard`, while input validation uses `@Valid` and comment-level invariants live in each service.)*

- **Read (`ReadCommentService`):** `accessGuard.requirePostAccess(userId, postId, teamId, false)` — verifies active post (`404`), optional `X-Team-Id` matches `post.teamId` (`404`), and `ACTIVE` membership (`403`).
- **Create (`CreateCommentService`):** `@Valid` rejects null/blank `content` (`400 VALIDATION_ERROR`); `accessGuard.requirePostAccess(userId, postId, null, true)` (`403` for `READER`/`PENDING`/non-member, `404` for deleted/missing post); when `replyToId != null`, verifies `commentProvider.findById(replyToId)` exists (`404`), belongs to `postId` (`404`), and is not `DELETED` (`409 CONFLICT`).
- **Update (`UpdateCommentService`):** `@Valid` rejects null/blank `content` (`400`); `accessGuard.requirePostAccess(userId, postId, null, true)`; verifies comment exists & `postId.equals(comment.postId)` (`404 NOT_FOUND`), `comment.status != "DELETED"` (`409 CONFLICT`), and `userId.equals(comment.createBy)` (`403 FORBIDDEN`, creator only).
- **Delete (`DeleteCommentService`):** `accessGuard.requirePostAccess(userId, postId, null, true)`; verifies comment exists & `postId.equals(comment.postId)` (`404 NOT_FOUND`), `comment.status != "DELETED"` (`409 CONFLICT`), and caller is creator or `TeamRole.isTeamAdmin(membership.getRole())` (`403 FORBIDDEN`).

---

## 5. Internal Execution Flows

### 5.1 Read Comments (`ReadCommentService.readComment`)
- Constants: `defaultLimit = 50`, `cacheIndexLimit = 500`.
1. Validates active post & active team membership via `accessGuard.requirePostAccess(userId, postId, teamId, false)`.
2. **Index lookup (`getCommentIds`):**
   - Queries `commentRedisDao.getCommentIdsBeforeCursor(postId, cursorId, 50)`.
   - Miss & `cursorId == null`: queries MySQL top `500` IDs with `status != 'DELETED'` (using `idx_comment_post_id_status`), warms `POST_COMMENT_INDEX`, returns top `50`.
   - Miss & `cursorId != null`: queries MySQL `50` IDs `< cursorId` without mutating ZSET.
3. **Hydration (`getCommentInfo`):** `getCommentsBatch` -> Map pool -> MySQL `getCommentByCommentIdIn` -> `saveCommentBatch`.
4. **Reply hydration:** Deduplicates `replyToId`s into `replyIds` and runs `getCommentInfo(replyIds)`.
5. Builds `List<CommentResponse>`: skips top-level comments where `status == "DELETED"`, and applies a defense-in-depth read guard populating `replyToId`/`replyContent`/`replierId` **only** when `postId.equals(replyComment.getPostId())` (while preserving `"COMMENT HAS BEEN DELETED"` for deleted same-post parents).

### 5.2 Create / Update / Delete Comment
- **Create (`CreateCommentService`):** Validates via `accessGuard.requirePostAccess(..., true)` + optional `replyToId` check via `CommentProvider` -> persists `Comment(status="DEFAULT")` -> dispatches `CREATE_COMMENT` to `/topic/post.{postId}` -> `afterCommit()` calls `commentRedisDao.saveComment(postId, cacheComment)` (`COMMENT_DATA` + Lua `ADD_IF_EXISTS_SCRIPT` on `POST_COMMENT_INDEX`).
- **Update (`UpdateCommentService`):** Validates via `accessGuard.requirePostAccess(..., true)` + same-post/active/creator checks -> updates `content`, `status="EDITED"`, `updateAt`, `updateBy` -> dispatches `UPDATE_COMMENT` to `/topic/post.{postId}` -> `afterCommit()` calls `commentRedisDao.deleteCommentData(commentId)`.
- **Delete (`DeleteCommentService`):** Validates via `accessGuard.requirePostAccess(..., true)` + same-post/active/creator-or-admin checks -> sets `content="COMMENT HAS BEEN DELETED"`, `status="DELETED"`, `updateAt`, `updateBy` -> dispatches `DELETE_COMMENT` to `/topic/post.{postId}` -> `afterCommit()` calls `deleteCommentData(commentId)` and `deleteCommentIndex(postId, commentId)` (`ZREM`).

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

| Service | Event Type | Destination | Payload (`CommentPayload`) |
| :--- | :--- | :--- | :--- |
| `CreateCommentService` | `CREATE_COMMENT` | `/topic/post.{postId}` | `commentId`, `content`, `status`, `createAt`, `createBy`, `replyToId`, `postId` |
| `UpdateCommentService` | `UPDATE_COMMENT` | `/topic/post.{postId}` | `commentId`, `postId`, `content`, `status="EDITED"`, `updateAt`, `updateBy` |
| `DeleteCommentService` | `DELETE_COMMENT` | `/topic/post.{postId}` | `commentId`, `postId`, `status="DELETED"`, `content="COMMENT HAS BEEN DELETED"` |

---

## 7. File Attachment Flow & MySQL `content` Format

Comment attachments (`COMMENT_FILE`, max 50 MB) are uploaded via [PrivateStorageController](../Storage/README.md) to `peacock-bucket-private` (`posts/{postId}/{uuid}_{fileName}`), and committed by `MinioWebhookService` invoking `CreateCommentService.createComment`. `comment.content` stores a serialized JSON string inside the MySQL `TEXT` column — e.g. `{"type":"pdf","contentPayload":"reportX.pdf","fileKey":"posts/...","fileName":"reportX.pdf","mimeType":"application/pdf","fileSize":12345}` (escaped in SQL dumps as `'{\"type\":\"pdf\",\"contentPayload\":\"reportX.pdf\",...}'`). Downloads require `X-User-Id` passing `AccessGuard.requirePostAccess(userId, postId, null, false)`.
