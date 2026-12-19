# Module: Post (`post`)

> **Scope:** Team-scoped discussion posts with CRUD operations, single-post detail lookup with cross-team IDOR protection, cursor-paginated feed (`limit = 40`), and cascading comment-index cleanup on delete.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/PostController.java` | `/api/v1/teams/{teamId}/posts` endpoints |
| Services | `service/post/CreatePostService.java`, `ReadPostService.java`, `UpdatePostService.java`, `DeletePostService.java` | Use-case logic & post-level invariants |
| Access Guard | `security/guard/AccessGuard.java` | `requireTeamMember`, `requireTeamWriter`, `requirePostAccess` (strictly enforces active team & `ACTIVE` membership) |
| Pure Provider | `service/provider/PostProvider.java` | Read-only cached `findById(postId)` and `toCachePost` mapper |
| Cache DAO | `infrastructure/cache/PostRedisDao.java`, `CommentRedisDao.java` | `TEAM_POST_INDEX`, `POST_DATA`, and child `POST_COMMENT_INDEX` deletion |
| Cache Model | `infrastructure/cache/models/CachePost.java` | 1:1 flat mirror of `post` table |
| Repository | `repository/implementation/PostRepository.java` | `findPostIdByTeamIdAndPostIdLessThanOrderByPostIdDesc`, `getPostsByPostIdIn` |
| Entity | `models/Post.java` | MySQL `post` table: `KEY idx_post_team_id_status (team_id, post_id, status)` |

---

## 2. REST API Contract

Base path: `/api/v1/teams/{teamId}/posts`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/posts` | No | `X-User-Id` *(optional `X-Membership-Id` ignored)* | `?cursorPostId={snowflakeId}` (optional) | `200 OK` -> `List<PostResponse>` (page size `40`) |
| `GET` | `/api/v1/teams/{teamId}/posts/{postId}` | No | `X-User-Id` *(optional `X-Membership-Id` ignored)* | — | `200 OK` -> `PostResponse` |
| `POST` | `/api/v1/teams/{teamId}/posts` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `CreatePostRequest(title, description)` | `201 Created` |
| `PUT` | `/api/v1/teams/{teamId}/posts/{postId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `UpdatePostRequest(title, description)` | `200 OK` |
| `DELETE` | `/api/v1/teams/{teamId}/posts/{postId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | — | `200 OK` |

---

## 3. Redis Keys & Cache Strategy (`PostRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Cap (`MAX_INDEX_SIZE`) |
| :--- | :--- | :--- | :--- | :---: |
| `TEAM_POST_INDEX` | `peacockxt:team:{teamId}:post_index` | `ZSET` (`String` `%019d`, `score=0.0`) | `3 days` (+ jitter) | `500` |
| `POST_DATA` | `peacockxt:post:{postId}` | `VALUE` (`CachePost`) | `7 days` (+ jitter) | — |

---

## 4. Authorization & Validation Rules (`AccessGuard` + Local Service Invariants)

*(Team/post access and `READER` checks delegate to `AccessGuard`; input shape uses `@Valid` DTO validation; post-level invariants throw semantic `AppException` status codes.)*

- **List (`ReadPostService.getPosts`):** `accessGuard.requireTeamMember(userId, teamId)` (`404` if missing/deleted team; `403` if non-member, `PENDING`, or `DELETED` membership).
- **Detail (`ReadPostService.getPostDetail`):** `accessGuard.requirePostAccess(userId, postId, teamId, false)` (`404 NOT_FOUND` if post is missing, `DELETED`, or belongs to another team; `403 FORBIDDEN` if caller lacks active membership).
- **Create (`CreatePostService`):** `@Valid CreatePostRequest` rejects null/blank `title` (`400 VALIDATION_ERROR`); `accessGuard.requireTeamWriter(userId, teamId)` (`403 FORBIDDEN` for `READER`, `PENDING`, `DELETED`, or non-member).
- **Update (`UpdatePostService`):** `@Valid UpdatePostRequest` rejects null/blank `title` (`400`); `accessGuard.requireTeamWriter(updaterId, teamId)` (`403`); verifies post exists & `teamId.equals(post.getTeamId())` (`404 NOT_FOUND`), `post.status != "DELETED"` (`409 CONFLICT`), and `updaterId.equals(post.getCreateBy())` (`403 FORBIDDEN`, creator only).
- **Delete (`DeletePostService`):** `accessGuard.requireTeamWriter(updaterId, teamId)` (`403`); verifies post exists & `teamId.equals(post.getTeamId())` (`404 NOT_FOUND`), `post.status != "DELETED"` (`409 CONFLICT`), and caller is creator or `TeamRole.isTeamAdmin(membership.getRole())` (`403 FORBIDDEN`).

---

## 5. Internal Execution Flows

### 5.1 List Team Posts (`ReadPostService.getPosts`)
- Constants: `limit = 40`, `cacheLimit = 500`.
1. Validates via `accessGuard.requireTeamMember(userId, teamId)`.
2. Calls `postRedisDao.getPostIdsBeforeCursor(teamId, cursorPostId, 40)`.
   - Miss & `cursorPostId == null`: queries MySQL top `500` non-deleted post IDs (using `idx_post_team_id_status`), calls `postRedisDao.savePostIndexes(dbIds, teamId)`, takes top `40`.
   - Miss & `cursorPostId != null`: queries MySQL `40` non-deleted IDs `< cursorPostId` without writing to ZSET.
3. Hydrates via `getPostsBatch` -> Map pool -> MySQL `getPostsByPostIdIn` -> `savePostBatch`.
4. Returns `List<PostResponse>` skipping any `status == "DELETED"` entries (`createAt`/`updateAt` serialize as ISO-8601 strings per `JacksonConfig`).

### 5.2 Create / Update / Delete Post
- **Create (`CreatePostService`):** Validates via `accessGuard.requireTeamWriter` -> persists `Post(status="DEFAULT")` -> dispatches `CREATE_POST` to `/topic/team.{teamId}` -> `afterCommit()` calls `postRedisDao.savePost(teamId, cachePost)` (`POST_DATA` + Lua `ADD_IF_EXISTS_SCRIPT` on `TEAM_POST_INDEX`).
- **Update (`UpdatePostService`):** Validates via `accessGuard.requireTeamWriter` + creator/active checks -> updates `title`, `description`, `status="UPDATED"`, `updateAt` -> dispatches `UPDATE_POST` to `/topic/team.{teamId}` -> `afterCommit()` calls `postRedisDao.deletePostData(postId)`.
- **Delete (`DeletePostService`):** Validates via `accessGuard.requireTeamWriter` + creator/admin & active checks -> sets `status="DELETED"`, `updateAt` -> dispatches `DELETE_POST` to `/topic/team.{teamId}` -> `afterCommit()` runs three `safeInvalidate` operations:
  1. `postRedisDao.deletePostData(postId)` (`DEL POST_DATA`)
  2. `postRedisDao.deletePostIndex(teamId, postId)` (`ZREM TEAM_POST_INDEX`)
  3. `commentRedisDao.deletePostCommentIndex(postId)` (`DEL POST_COMMENT_INDEX`)

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

| Service | Event Type | Destination | Payload (`PostPayload`) |
| :--- | :--- | :--- | :--- |
| `CreatePostService` | `CREATE_POST` | `/topic/team.{teamId}` | `postId`, `title`, `description`, `status`, `createAt`, `createBy`, `updateAt`, `updateBy`, `teamId` |
| `UpdatePostService` | `UPDATE_POST` | `/topic/team.{teamId}` | `postId`, `teamId`, `updateBy`, `updateAt`, `createAt`, `title`, `description` |
| `DeletePostService` | `DELETE_POST` | `/topic/team.{teamId}` | `postId`, `teamId` |
