# Module: Channel Message (`message`)

> **Scope:** Realtime channel messaging, reply-target hydration, cursor-paginated message history (`limit = 30`), edit flow, and **visible Tombstone** deletion.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/MessageController.java` | `/api/v1/channels/{channelId}/messages` endpoints |
| Services | `service/message/CreateMessageService.java`, `ReadMessageService.java`, `EditMessageService.java`, `DeleteMessageService.java` | Use-case logic |
| Policy | `policy/MessagePolicy.java` | Active channel checks, membership ownership & team binding, `READER` block, non-blank content, cross-channel `replyId`/message IDOR guards, author-only edit/delete, tombstone protection |
| Provider | `service/provider/MessageProvider.java` | Cached single-message helper |
| Cache DAO | `infrastructure/cache/MessageRedisDao.java` | `CHANNEL_MSG_INDEX` ZSET + `MESSAGE_DATA` |
| Cache Model | `infrastructure/cache/models/CacheMessage.java` | 1:1 flat mirror of `message` table |
| Repository | `repository/implementation/MessageRepository.java` | `getMessageIdsByCursorId`, `getMessagesByListOfMessageId`, `getMessagesByMessageId` |
| Entity | `models/Message.java` | MySQL `message` table: `KEY idx_channel_message (channel_id, message_id)` |

---

## 2. REST API Contract

Base path: `/api/v1/channels/{channelId}/messages`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/channels/{channelId}/messages` | No | `X-Membership-Id` | `?cursorId={snowflakeId}` (optional) | `200 OK` -> `List<MessageResponse>` (page size `30`) |
| `POST` | `/api/v1/channels/{channelId}/messages` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | `CreateMessageRequest(content, replyId)` | `201 Created` |
| `PUT` | `/api/v1/channels/{channelId}/messages/{messageId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | `EditMessageRequest(content)` | `200 OK` |
| `DELETE` | `/api/v1/channels/{channelId}/messages/{messageId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | — | `200 OK` |

---

## 3. Redis Keys & Cache Strategy (`MessageRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Cap (`MAX_INDEX_SIZE`) |
| :--- | :--- | :--- | :--- | :---: |
| `CHANNEL_MSG_INDEX` | `peacockxt:channel:{channelId}:msg_index` | `ZSET` (`String` `%019d`, `score=0.0`) | `3 days` (+ jitter) | `300` |
| `MESSAGE_DATA` | `peacockxt:message:{messageId}` | `VALUE` (`CacheMessage`) | `7 days` (+ jitter) | — |

---

## 4. Authorization & Policy Rules (`MessagePolicy`)

- **`validateCanReadMessage(channelId, membershipId)`:** Channel exists & `status != "DELETED"`, membership exists, `channel.teamId == membership.teamId`.
- **`validateCanCreateMessage(channelId, membershipId, userId)`:** *(3-arg overload, also called by `PrivateStorageController` for `MESSAGE_FILE` upload policies)* Channel exists & `status != "DELETED"`, user exists, membership exists, `membership.userId == userId` (blocks membership spoofing), `channel.teamId == membership.teamId` (blocks cross-team writes), and `!teamPermission.isReader(membershipId, userId)`.
- **`validateCanCreateMessage(channelId, membershipId, userId, content, replyId)`:** *(5-arg overload used by `CreateMessageService`)* Runs the 3-arg check above, rejects null/blank `content` (`400`), and when `replyId != null` verifies the target message exists via `MessageProvider` and belongs to the same `channelId`.
- **`validateCanEditMessage(channelId, message, userId, membershipId, content)`:** Active channel, valid user & membership owned by `userId` in `channel.teamId`, message exists & `message.channelId == channelId` (blocks cross-channel IDOR), author-only (`userId == message.senderId`), author not demoted to `READER`, `message.status != "DELETED"` (blocks tombstone resurrection), and non-blank `content`.
- **`validateCanDeleteMessage(channelId, message, userId, membershipId)`:** Active channel, valid user & membership owned by `userId` in `channel.teamId`, message exists & `message.channelId == channelId` (blocks cross-channel IDOR), author-only (`userId == message.senderId`, checked before `DELETED` status to avoid leaking deletion state to outsiders), and `message.status != "DELETED"` (blocks duplicate deletion).

---

## 5. Internal Execution Flows

### 5.1 Read Messages & Reply Hydration (`ReadMessageService.readMessages`)

```mermaid
flowchart TD
    REQ["GET /channels/{id}/messages?cursorId"] --> POL["MessagePolicy.validateCanReadMessage"]
    POL --> ZSET["MessageRedisDao.getMessageIdsBeforeCursor (limit=30)"]
    ZSET -->|"Hit (non-empty)"| HYDRATE["getMessages(channelId, ids)"]
    ZSET -->|"Miss & cursorId==null"| DB1["MySQL top 300 IDs -> saveMessageIdsBatch -> take 30"]
    ZSET -->|"Miss & cursorId!=null"| DB2["MySQL 30 IDs < cursorId (no ZSET write)"]
    DB1 --> HYDRATE
    DB2 --> HYDRATE
    HYDRATE --> MGET["MGET MESSAGE_DATA -> Map pool -> DB fallback for misses -> multiSetWithTtl"]
    MGET --> REPLY["Deduplicate replyToIds (LinkedHashSet) -> getMessages(channelId, replyIds)"]
    REPLY --> RESP["Build List<MessageResponse> (includes Tombstone DELETED rows)"]
```

- **Pagination constants:** `limitIndexAndValue = 30`, `limitIndexPageForCacheMiss = 300`.
- **Reply deduplication:** Uses `LinkedHashSet<Long>` so multiple messages replying to the same parent ID fetch that parent only once.
- **Channel scoping (DB + Cache):** Both `MessageRepository.getMessagesByListOfMessageId(channelId, missingIds)` and the Redis cache-hit loop in `ReadMessageService.getMessages` verify `Objects.equals(channelId, m.getChannelId())` as defense-in-depth against cross-channel reply leaks.

### 5.2 Create Message (`CreateMessageService.createMessage`)
1. `messagePolicy.validateCanCreateMessage(channelId, membershipId, senderId, content, replyId)`.
2. Persists `Message` with Snowflake ID, `status = "DEFAULT"`, `channel` reference proxy inside `@Transactional`.
3. Dispatches `CREATE_MESSAGE` to `/topic/channel.{channelId}` (fires `afterCommit()`).
4. On `afterCommit()`: calls `messageRedisDao.saveMessage(channelId, cacheMessage)` which writes `MESSAGE_DATA` and executes `ADD_IF_EXISTS_SCRIPT` on `CHANNEL_MSG_INDEX`.

### 5.3 Edit Message (`EditMessageService.editMessage`)
1. Loads managed `Message`, validates via `messagePolicy.validateCanEditMessage(channelId, message, userId, membershipId, content)`, updates `status = "EDITED"`, `content`, `updateAt`, saves to MySQL.
2. Dispatches `UPDATE_MESSAGE` to `/topic/channel.{channelId}` (fires `afterCommit()`).
3. On `afterCommit()`: evicts `MESSAGE_DATA` via `messageRedisDao.deleteMessageData(messageId)`.

### 5.4 Tombstone Delete (`DeleteMessageService.deleteMessage`)
1. Loads managed `Message`, validates via `messagePolicy.validateCanDeleteMessage(channelId, message, userId, membershipId)`.
2. Mutates row in-place: `status = "DELETED"`, `content = "Message has been deleted"`, `updateAt = now`, saves to MySQL.
3. Dispatches `DELETE_MESSAGE` to `/topic/channel.{channelId}` (fires `afterCommit()`).
4. On `afterCommit()`: calls **`messageRedisDao.deleteMessageData(messageId)` ONLY** — deliberately keeps `messageId` in `CHANNEL_MSG_INDEX` so timeline positions and reply targets resolve to the tombstone row on next read.

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

| Service | Event Type | Destination | Payload (`MessagePayload`) |
| :--- | :--- | :--- | :--- |
| `CreateMessageService` | `CREATE_MESSAGE` | `/topic/channel.{channelId}` | `messageId`, `content`, `createAt`, `replyToId`, `status`, `updateAt`, `senderId`, `channelId` |
| `EditMessageService` | `UPDATE_MESSAGE` | `/topic/channel.{channelId}` | `messageId`, `status="EDITED"`, `updateAt`, `content`, `channelId` |
| `DeleteMessageService` | `DELETE_MESSAGE` | `/topic/channel.{channelId}` | `messageId`, `channelId`, `status="DELETED"`, `content="Message has been deleted"` |

---

## 7. Known Caveats & Invariants

- **File Attachment Flow & MySQL JSON Format:** Channel file attachments (`MESSAGE_FILE`, max 50 MB) are uploaded via [PrivateStorageController](../Storage/README.md) (`POST /api/v1/private-storage/upload-policy`) to `peacock-bucket-private` (`channels/{channelId}/{uuid}_{fileName}`), and committed by `MinioWebhookService` invoking `CreateMessageService.createMessage`. For both client-sent messages and webhook-created attachments, `message.content` stores a serialized JSON string inside the MySQL `TEXT` column — e.g. `{"type":"pdf","contentPayload":"reportX.pdf","fileKey":"...","fileName":"reportX.pdf","mimeType":"application/pdf","fileSize":12345}` (escaped in SQL dumps as `'{\"type\":\"pdf\",\"contentPayload\":\"reportX.pdf\",...}'`). Downloading requires `GET /api/v1/private-storage/download-url` or `POST /api/v1/private-storage/batch-download-urls` with `X-User-Id` and `X-Membership-Id`.
- **Tombstone Content Format:** Normal messages store JSON content (`{"type":"text","contentPayload":"..."}`), whereas `DeleteMessageService` overwrites `content` with plain string `"Message has been deleted"`. Clients must inspect `status === "DELETED"` before JSON-parsing `content`.
- `MessageRepository` queries intentionally do **not** filter `status != 'DELETED'` so Tombstone records paginate seamlessly with active messages.
