# Module: Custom Emoji (`emoji`)

> **Scope:** Team-scoped custom emoji reads/deletions, Redis Hash caching, MinIO object cleanup on deletion, and realtime team broadcasts.
> **Emoji Uploads:** Zero-Trust WebP emoji creation is initiated via [PublicStorageController](../Storage/README.md) (`POST /api/v1/public-storage/upload-policy` with `type="SERVER_EMOJI"`, max 1 MB, `image/webp` only) and committed exclusively by `MinioWebhookService` upon MinIO upload (`POST /api/v1/teams/{teamId}/emojis` has been removed).

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/EmojiController.java` | `/api/v1/teams/{teamId}/emojis` endpoints |
| Service | `service/storage/EmojiService.java` | `createEmoji`, `deleteEmoji`, `getAllCustomEmojisOfTeam` |
| Access Guard | `security/guard/AccessGuard.java` | `requireTeamMember` (reads) and `requireTeamWriter` (create/delete; blocks `READER`, `PENDING`, `DELETED`, non-member) |
| Cache DAO | `infrastructure/cache/EmojiRedisDao.java` | Per-team Redis `HASH` (`TEAM_EMOJIS`) |
| Cache Model | `infrastructure/cache/models/CacheCustomEmoji.java` | 1:1 flat mirror of `custom_emoji` table |
| Repository | `repository/implementation/CustomEmojiRepository.java` | `getCustomEmojiByTeamIdAndEmojiName` (filters `status != 'DELETED'`), `getCustomEmojisByTeamId`, `findDeletedEmoji` |
| Entity | `models/CustomEmoji.java` | MySQL `custom_emoji`: `UNIQUE uk_team_emoji_name (team_id, emoji_name)`, `KEY idx_team_emoji (team_id, emoji_name)` |

---

## 2. REST API Contract

Base path: `/api/v1/teams/{teamId}/emojis`

| Method | Path | `@Idempotent` | Required Headers | Request | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/emojis` | No | `X-User-Id` | — | `200 OK` -> `List<EmojiResponse>` |
| `DELETE` | `/api/v1/teams/{teamId}/emojis/{emojiName}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | — | `204 No Content` |

---

## 3. Redis Keys & Cache Strategy (`EmojiRedisDao`)

| `RedisKey` | Pattern | Type | Hash Field -> Value | Base TTL |
| :--- | :--- | :--- | :--- | :--- |
| `TEAM_EMOJIS` | `peacockxt:team:{teamId}:emojis` | `HASH` | `emojiName` -> `CacheCustomEmoji` (`customEmojiRedisTemplate`) | `7 days` (+ jitter) |

---

## 4. Internal Execution Flows

### 4.1 List All Team Emojis (`EmojiService.getAllCustomEmojisOfTeam`)
1. Enforces `accessGuard.requireTeamMember(userId, teamId)` (`404 NOT_FOUND` if missing/deleted team, `403 FORBIDDEN` if non-member/`PENDING`/`DELETED`).
2. Reads `emojiRedisDao.getAllEmojis(teamId)` (`HGETALL`).
   - If non-empty -> filters out any `DELETED` entries and returns `List<EmojiResponse>`.
3. On cache miss: queries `customEmojiRepository.getCustomEmojisByTeamId(teamId, "DEFAULT")`, maps to `CacheCustomEmoji`, populates Redis via `emojiRedisDao.setAllEmoji(teamId, cacheEmojis)` (`HSET` + `EXPIRE`), and returns responses.

### 4.2 Create Custom Emoji (Webhook-Driven via `MinioWebhookService` -> `EmojiService.createEmoji`)
1. Client requests a locked `image/webp` (max 1 MB) `UploadPolicyResponse` from `POST /api/v1/public-storage/upload-policy` with `type="SERVER_EMOJI"`, `teamId`, and `emojiName` (checked upfront via `accessGuard.requireTeamWriter` -> `403` for `READER`/`PENDING`/non-member, `400` for invalid name, `409 CONFLICT` if active name already exists).
2. After the client POSTs the WebP image to `uploadUrl` (`/peacock-bucket-public`), MinIO triggers `MinioWebhookService`, which validates the ticket and invokes `emojiService.createEmoji(teamId, userId, name, objectKey)`:
   - Enforces `accessGuard.requireTeamWriter(userId, teamId)`.
   - Calls `customEmojiRepository.findDeletedEmoji(teamId, name)`; if a prior soft-deleted row exists with the same name, hard-deletes and flushes it first so Hibernate executes `DELETE` before `INSERT` (allowing immediate name reuse without violating `uk_team_emoji_name`).
   - Persists `CustomEmoji(emojiId=snowflake, teamId, emojiName, imageUrl=objectKey, status="DEFAULT")` in MySQL (`uk_team_emoji_name`).
   - Dispatches `CREATE_EMOJI` to `/topic/team.{teamId}` (`afterCommit()`).
   - Calls `emojiRedisDao.saveEmoji(teamId, cacheEmoji)` if `TEAM_EMOJIS` hash exists (`afterCommit()`).
   - If persistence throws (e.g., duplicate race), `MinioWebhookService` rolls back the committed marker and removes the uploaded WebP object from MinIO.

### 4.3 Delete Custom Emoji (`EmojiService.deleteEmoji`)
1. Enforces `accessGuard.requireTeamWriter(userId, teamId)` (`403 FORBIDDEN` for non-member/`PENDING`/`READER`, `404` for deleted team), and looks up active emoji via `getCustomEmojiByTeamIdAndEmojiName(teamId, emojiName)` (excludes `DELETED` rows; throws `404 NOT_FOUND` if missing or already deleted).
2. Captures `oldImageUrl`, sets `status = "DELETED"`, and saves to MySQL.
3. Dispatches `DELETE_EMOJI` to `/topic/team.{teamId}` (fires `afterCommit()`).
4. On `afterCommit()`: removes `emojiName` from `TEAM_EMOJIS` hash (`HDEL` via `safeInvalidate`) and deletes `oldImageUrl` from MinIO via `publicStorageUploader.deleteObject(oldImageUrl)` if `oldImageUrl.startsWith("emojis/")`.

---

## 5. Realtime Event Contract (RabbitMQ / WebSocket)

| Method | Event Type | Destination | Payload (`EmojiPayload`) |
| :--- | :--- | :--- | :--- |
| `createEmoji` | `CREATE_EMOJI` | `/topic/team.{teamId}` | `emojiId`, `imageUrl`, `status="DEFAULT"` |
| `deleteEmoji` | `DELETE_EMOJI` | `/topic/team.{teamId}` | `emojiId`, `status="DELETED"` |

---

## 6. Known Caveats & Invariants

- **Soft-Deleted Emoji Name Reuse:** `CustomEmojiRepository.getCustomEmojiByTeamIdAndEmojiName` filters `AND e.status != 'DELETED'`, and `EmojiService.createEmoji` deletes + flushes any soft-deleted row returned by `findDeletedEmoji(teamId, name)` before inserting, enabling immediate reuse of deleted emoji names under `uk_team_emoji_name`.
- `EmojiRedisDao.saveEmoji` uses two separate commands (`hasKey` + `put`) rather than an atomic Lua script.
