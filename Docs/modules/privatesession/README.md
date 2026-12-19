# Module: Private Session (`privatesession`)

> **Scope:** 1-on-1 direct-message conversation sessions with canonical user-pair ordering (`connector_id < receiver_id`) and per-user inbox indexing.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/PrivateSessionController.java` | `/api/v1/users/me/private-sessions*` and `/api/v1/private-sessions` |
| Services | `service/privatesession/CreatePrivateSession.java`, `ReadPrivateSession.java` | Session creation & inbox/pair lookup |
| Access Guard | `security/guard/AccessGuard.java` | `requireActiveCaller`, `requireActiveTargetUser`, `requireSessionParticipant` |
| Pure Provider | `service/provider/PrivateSessionProvider.java` | Read-only cached `findById(sessionId)` and `toCachePrivateSession` mapper |
| Cache DAO | `infrastructure/cache/PrivateSessionRedisDao.java` | `USER_INBOX_INDEX` ZSET + `PRIVATE_SESSION_INFO` |
| Cache Model | `infrastructure/cache/models/CachePrivateSession.java` | 1:1 flat mirror of `private_session` table |
| Repository | `repository/implementation/PrivateSessionRepository.java` | `getPrivateSessionIdsByUserId`, `findByConnectorIdAndReceiverId`, `getPrivateSessionListByIds`, `getPrivateSessionById` |
| Entity | `models/PrivateSession.java` | MySQL `private_session`: `UNIQUE (connector_id, receiver_id)`, `idx_connector_receiver`, `idx_receiver` |

---

## 2. REST API Contract

Base path: `/api/v1`

| Method | Path | `@Idempotent` | Required Headers | Request | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/users/me/private-sessions` | No | `X-User-Id` | — | `200 OK` -> `List<PrivateSessionResponse>` |
| `GET` | `/api/v1/users/me/private-sessions/with/{targetUserId}` | No | `X-User-Id` | — | `200 OK` -> `PrivateSessionResponse` |
| `POST` | `/api/v1/private-sessions` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | `CreatePrivateSessionRequest(targetUserId)` | `201 Created` |

---

## 3. Redis Keys & Cache Strategy (`PrivateSessionRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Cap (`MAX_INDEX_SIZE`) |
| :--- | :--- | :--- | :--- | :---: |
| `USER_INBOX_INDEX` | `peacockxt:user:{userId}:inbox` | `ZSET` (`String` `%019d`, `score=0.0`) | `7 days` (+ jitter) | `1000` |
| `PRIVATE_SESSION_INFO` | `peacockxt:private_session:{sessionId}:info` | `VALUE` (`CachePrivateSession`) | `7 days` (+ jitter) | — |

---

## 4. Canonical Pair Invariant

To guarantee at most one 1-on-1 session between any two users `{A, B}` regardless of who initiates:
- Both `CreatePrivateSession` and `ReadPrivateSession.getSinglePrivateSessionByUser` normalize:
  - `connectorId = Math.min(userA, userB)`
  - `receiverId  = Math.max(userA, userB)`
- Enforced at the database level by `UNIQUE (connector_id, receiver_id)`.

---

## 5. Internal Execution Flows

### 5.1 Create Private Session (`CreatePrivateSession.createPrivateSession`)
1. Validates `accessGuard.requireActiveCaller(connectorId)` (`401`/`403`) and `accessGuard.requireActiveTargetUser(receiverId)` (`400`/`404`/`403`).
2. Rejects self-DM (`connectorId.equals(receiverId)` -> `400 VALIDATION_ERROR`).
3. Normalizes `smallerId = min(receiverId, connectorId)`, `largerId = max(receiverId, connectorId)`, and rejects duplicates via `findByConnectorIdAndReceiverId(smallerId, largerId)` (`409 CONFLICT`).
4. Persists `PrivateSession` with Snowflake ID, `status = "DEFAULT"`, and `createBy = connectorId` inside `@Transactional`.
5. On `afterCommit()`:
   - Calls `privateSessionRedisDao.addSessionToReceiverIdAndConnectorId(receiverId, connectorId, sessionId)` — executes `ADD_IF_EXISTS_SCRIPT` on **both** users' `USER_INBOX_INDEX` ZSETs.
   - Writes `PRIVATE_SESSION_INFO` via `saveSessionInfo`.

### 5.2 Read All User Sessions (`ReadPrivateSession.getPrivateSessionByUser`)
1. Validates `accessGuard.requireActiveCaller(userId)` (`401`/`403`).
2. Reads `USER_INBOX_INDEX` via `ZREVRANGE 0 -1` (`getAllSessionInbox`).
3. On miss/empty, queries `privateSessionRepository.getPrivateSessionIdsByUserId(userId)` (`connectorId = :userId OR receiverId = :userId ORDER BY id DESC`) and warms `USER_INBOX_INDEX` via `saveAllSessionIdsToInbox`.
4. Hydrates details via Map-based batch loader (`getSessionBatch` -> MySQL `getPrivateSessionListByIds` for misses -> `saveSessionInfoBatch`).
5. Computes `partnerId` dynamically for each session (`connectorId == userId ? receiverId : connectorId`).

### 5.3 Read Single Session With Target (`ReadPrivateSession.getSinglePrivateSessionByUser`)
1. Validates `accessGuard.requireActiveCaller(userId)` and `accessGuard.requireActiveTargetUser(targetId)`.
2. Normalizes `(min, max)` and performs an **O(1) unique-index lookup** `findByConnectorIdAndReceiverId(smallerId, largerId)` (`404 NOT_FOUND` if absent).
3. Caches `PRIVATE_SESSION_INFO` and returns `PrivateSessionResponse(privateSessionId, partnerId = targetId)`.

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

- **Published Events:** None currently dispatched by `CreatePrivateSession`.

---

## 7. Known Caveats & Invariants

- **Inbox Pagination Cap:** `getAllSessionInbox` returns the entire cached ZSET (`0..-1`), capped at `MAX_INDEX_SIZE = 1000`. Cursor pagination is not yet implemented for user inboxes.
