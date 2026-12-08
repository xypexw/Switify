# Module: Direct Message (`directmessage`)

> **Scope:** 1-on-1 direct messaging inside a `PrivateSession`, participant IDOR enforcement, reply-target hydration, cursor pagination (`limit = 50`), editing, and **visible Tombstone** deletion.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/DirectMessageController.java` | `/api/v1/private-sessions/{sessionId}/messages` endpoints |
| Services | `service/directmessage/CreateDirectMessageService.java`, `ReadDirectMessageService.java`, `UpdateDirectMessageService.java`, `DeleteDirectMessageService.java` | Use-case flows |
| Providers | `service/provider/PrivateSessionProvider.java`, `UserProvider.java`, `DirectMessageProvider.java` | Session participant validation & cached lookups |
| Cache DAO | `infrastructure/cache/DirectMessageRedisDao.java` | `SESSION_MSG_INDEX` ZSET + `DIRECT_MESSAGE_DATA` |
| Cache Model | `infrastructure/cache/models/CacheDirectMessage.java` | 1:1 flat mirror of `direct_message` table |
| Repository | `repository/implementation/DirectMessageRepository.java` | `getMessageIdsByCursorId`, `getDirectMessagesByMessageIdIn`, `getDirectMessageByMessageId` |
| Entity | `models/DirectMessage.java` | MySQL `direct_message` table: `KEY idx_session_message (session_id, message_id)` |

---

## 2. REST API Contract

Base path: `/api/v1/private-sessions/{sessionId}/messages`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/private-sessions/{sessionId}/messages` | No | `X-User-Id` | `?cursorId={snowflakeId}` (optional) | `200 OK` -> `List<DirectMessageResponse>` (page size `50`) |
| `POST` | `/api/v1/private-sessions/{sessionId}/messages` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | `CreateDirectMessageRequest(content, replyToId)` | `201 Created` |
| `PUT` | `/api/v1/private-sessions/{sessionId}/messages/{messageId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | `UpdateDirectMessageRequest(content)` | `200 OK` |
| `DELETE` | `/api/v1/private-sessions/{sessionId}/messages/{messageId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | — | `200 OK` |

---

## 3. Redis Keys & Cache Strategy (`DirectMessageRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Cap (`MAX_INDEX_SIZE`) |
| :--- | :--- | :--- | :--- | :---: |
| `SESSION_MSG_INDEX` | `peacockxt:session:{sessionId}:msg_index` | `ZSET` (`String` `%019d`, `score=0.0`) | `3 days` (+ jitter) | `300` |
| `DIRECT_MESSAGE_DATA` | `peacockxt:direct_message:{messageId}` | `VALUE` (`CacheDirectMessage`) | `7 days` (+ jitter) | — |

---

## 4. Authorization Rules

- **Read (`ReadDirectMessageService`):** Verifies `privateSession != null`, `userProvider.hasUser(userId)`, and **participant membership** (`userId.equals(connectorId) || userId.equals(receiverId)`).
- **Create (`CreateDirectMessageService`):** Rejects null/blank `content` (`400`), verifies `userProvider.hasUser(senderId)`, `privateSession != null`, and **participant membership** (`senderId` is `connectorId` or `receiverId`). When `replyToId != null`, verifies `replyTarget` exists (`DirectMessageProvider`), `replyTarget.sessionId == privateSessionId` (cross-session IDOR guard), and `replyTarget.status != "DELETED"`.
- **Update (`UpdateDirectMessageService`):** Rejects null/blank `content`, verifies `privateSession != null`, participant membership, message exists, `privateSessionId.equals(message.sessionId)` (cross-session IDOR guard), **sender-only ownership** (`currentUserId.equals(message.senderId)`), and `message.status != "DELETED"` (blocks tombstone resurrection).
- **Delete (`DeleteDirectMessageService`):** Verifies `privateSession != null`, participant membership, message exists, `privateSessionId.equals(message.sessionId)` (cross-session IDOR guard), **sender-only ownership** (`currentUserId.equals(message.senderId)`), and `message.status != "DELETED"` (blocks duplicate deletion & redundant broadcasts).

---

## 5. Internal Execution Flows

### 5.1 Read Direct Messages (`ReadDirectMessageService.readDirectMessage`)
- Constants: `defaultLimit = 50`, `cacheLimit = 300`.
1. Loads `CachePrivateSession` via `PrivateSessionProvider`, checks user exists and caller is a session participant.
2. **Index lookup (`getDirectMessageIndex`):**
   - Reads `directMessageRedisDao.getMessageIdsBeforeCursor(sessionId, cursorId, 50)`.
   - On miss & `cursorId == null`: queries MySQL top `300` IDs (`id < Long.MAX_VALUE ORDER BY id DESC`), calls `saveMessageIndexes(sessionId, indexes)` to warm `SESSION_MSG_INDEX`, returns top `50`.
   - On miss & `cursorId != null`: queries MySQL `50` IDs `< cursorId` without mutating the ZSET.
3. **Batch hydration (`getDirectMessages`):** `getMessagesBatch` -> Map pool -> MySQL `getDirectMessagesByMessageIdIn` for misses -> `multiSetMessageData`.
4. **Reply hydration (`replyMessageMapBuilder`):** Deduplicates `replyToId`s via `LinkedHashSet` and hydrates via `getDirectMessages`.
5. Builds `List<DirectMessageResponse>` preserving Tombstone (`DELETED`) rows, mapping `createAt`, and applying a defense-in-depth read guard that populates `replyToId`/`replyContent`/`replierId` **only** when `sessionId.equals(replyMessage.getSessionId())`.

### 5.2 Create Direct Message (`CreateDirectMessageService.createDirectMessage`)
1. Validates non-blank content, sender existence, session participation, and same-session non-deleted `replyToId` (when provided).
2. Persists `DirectMessage` with Snowflake ID, `status = "DEFAULT"`, `privateSession` proxy inside `@Transactional`.
3. Dispatches `CREATE_PRIVATE_MESSAGE` to `/topic/session.{privateSessionId}` (fires `afterCommit()`).
4. On `afterCommit()`: calls `directMessageRedisDao.saveMessage(privateSessionId, cacheDirectMessage)` (`DIRECT_MESSAGE_DATA` + Lua `ADD_IF_EXISTS_SCRIPT` on `SESSION_MSG_INDEX`).

### 5.3 Update Direct Message (`UpdateDirectMessageService.updatedDirectMessage`)
1. Validates non-blank content, session participation, cross-session ownership, sender-only authorship, and non-`DELETED` status; sets `status = "EDITED"`, `content`, `updatedAt`, saves to MySQL.
2. Dispatches `UPDATE_PRIVATE_MESSAGE` to `/topic/session.{privateSessionId}` (fires `afterCommit()`).
3. On `afterCommit()`: evicts `DIRECT_MESSAGE_DATA` via `deleteMessageData(directMessageId)`.

### 5.4 Tombstone Delete (`DeleteDirectMessageService.deletedDirectMessage`)
1. Validates session participation, cross-session ownership, sender-only authorship, and non-`DELETED` status.
2. Sets `status = "DELETED"`, `content = "Message have been deleted"`, `updatedAt = now`, saves to MySQL.
3. Dispatches `DELETED_PRIVATE_MESSAGE` to `/topic/session.{privateSessionId}` (fires `afterCommit()`).
4. On `afterCommit()`: calls `directMessageRedisDao.deleteMessageData(directMessageId)` only (keeps ID in `SESSION_MSG_INDEX` for Tombstone rendering).

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

| Service | Event Type | Destination | Payload (`PrivateMessagePayload`) |
| :--- | :--- | :--- | :--- |
| `CreateDirectMessageService` | `CREATE_PRIVATE_MESSAGE` | `/topic/session.{sessionId}` | `messageId`, `senderId`, `content`, `status`, `createAt`, `sendAt`, `updatedAt`, `replyToId`, `sessionId` |
| `UpdateDirectMessageService` | `UPDATE_PRIVATE_MESSAGE` | `/topic/session.{sessionId}` | `messageId`, `content`, `status="EDITED"`, `updatedAt` |
| `DeleteDirectMessageService` | `DELETED_PRIVATE_MESSAGE` | `/topic/session.{sessionId}` | `messageId`, `content="Message have been deleted"`, `updatedAt`, `status="DELETED"` |

---

## 7. Known Caveats & Invariants

- **File Attachment Flow & MySQL JSON Format:** DM file attachments (`DM_FILE`, max 50 MB) are uploaded via [PrivateStorageController](../Storage/README.md) to `peacock-bucket-private` (`sessions/{sessionId}/{uuid}_{fileName}`), and committed by `MinioWebhookService` invoking `CreateDirectMessageService.createDirectMessage`. `direct_message.content` stores a serialized JSON string in MySQL `TEXT` (e.g. `{"type":"pdf","contentPayload":"reportX.pdf","fileKey":"...","fileName":"reportX.pdf","mimeType":"application/pdf","fileSize":12345}`, escaped in SQL dumps as `'{\"type\":\"pdf\",\"contentPayload\":\"reportX.pdf\",...}'`). Downloads are gated by participant verification.
- Note exact event type spelling on delete: `"DELETED_PRIVATE_MESSAGE"` (past participle `DELETED_`), and Tombstone content string `"Message have been deleted"` (plain text; clients should check `status === "DELETED"` before JSON-parsing).
- `DirectMessageRepository` intentionally does not filter `status != 'DELETED'` to support Tombstone timelines.
