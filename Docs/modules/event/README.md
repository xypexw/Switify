# Module: Event (`event`)

> **Scope:** Team events listing (`limit = 20`), creation, and soft-deletion backed by `EventRedisDao` and MySQL `event`.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/EventController.java` | `/api/v1/teams/{teamId}/events` endpoints (`GET`, `POST`, `DELETE`) |
| Services | `service/event/CreateEventService.java`, `ReadEventService.java`, `DeleteEventService.java` | Team event CRUD, cache synchronization, and realtime broadcast |
| Access Guard | `security/guard/AccessGuard.java` | `requireTeamMember` / `requireTeamWriter` (enforces active team, `ACTIVE` membership, and `READER` block) |
| Cache DAO | `infrastructure/cache/EventRedisDao.java` | `TEAM_EVENT_INDEX` ZSET and `EVENT_DATA` cache read/write/invalidation |
| Cache Model | `infrastructure/cache/models/CacheEvent.java` | 1:1 flat mirror of `event` table (`eventId`, `title`, `content`, `status`, `createBy`, `createAt`, `startTime`, `endTime`, `teamId`) |
| Repository | `repository/implementation/EventRepository.java` | `getIndexByTeamIdAndCursorId`, `fetchEventBatchByEventId` |
| Entity | `models/Event.java` | MySQL `event` table: `KEY idx_event_team_id_status (team_id, event_id, status)` |

---

## 2. REST API Contract

Base path: `/api/v1/teams/{teamId}/events`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/events` | No | `X-User-Id` *(bound `required = false`, returns `401` if missing; optional `X-Membership-Id` ignored)* | `?cursorId={snowflakeId}` (optional) | `200 OK` -> `List<EventResponse>` (page size `20`) |
| `POST` | `/api/v1/teams/{teamId}/events` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `CreateEventRequest(title, content, startTime, endTime)` | `201 Created` |
| `DELETE` | `/api/v1/teams/{teamId}/events/{eventId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | — | `200 OK` |

---

## 3. Redis Keys & Cache Strategy (`EventRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Cap (`MAX_INDEX_SIZE`) |
| :--- | :--- | :--- | :--- | :---: |
| `TEAM_EVENT_INDEX` | `peacockxt:team:{teamId}:event_index` | `ZSET` (`String` `%019d`, `score=0.0`) | `3 days` (+ jitter) | `500` |
| `EVENT_DATA` | `peacockxt:event:{eventId}` | `VALUE` (`CacheEvent`) | `7 days` (+ jitter) | — |

---

## 4. Authorization & Validation Rules (`AccessGuard` + `@Valid`)

- **Read (`ReadEventService`):** `accessGuard.requireTeamMember(userId, teamId)` (`401` if unauthenticated, `404` if team missing/`DELETED`, `403` if non-member/`PENDING`/`DELETED`).
- **Create (`CreateEventService`):** `@Valid CreateEventRequest` enforces `@NotBlank title`, `@NotNull startTime`/`endTime`, and `@AssertTrue endTime.isAfter(startTime)` (`400 VALIDATION_ERROR`); `accessGuard.requireTeamWriter(creatorId, teamId)` (`404` deleted team, `403` for `READER`/`PENDING`/non-member).
- **Delete (`DeleteEventService`):** `accessGuard.requireTeamWriter(userId, teamId)` (`403`/`404`); verifies event exists & belongs to `teamId` (`404 NOT_FOUND`), not already `DELETED` (`409 CONFLICT`), and caller is creator or `TeamRole.isTeamAdmin(membership.getRole())` (`403 FORBIDDEN`).

---

## 5. Internal Execution Flows

### 5.1 Read Events (`ReadEventService.readEvent`)
- Constants: `PAGE_SIZE = 20`, `DEFAULT_LIMIT = 500`.
1. Validates active team and caller's active membership via `accessGuard.requireTeamMember(userId, teamId)`.
2. **Index lookup (`getEventIds`):**
   - `eventRedisDao.getEventIdsBeforeCursor(teamId, cursorId, 20)`.
   - Miss & `cursorId == null`: queries MySQL top `500` non-deleted event IDs (using `idx_event_team_id_status`), warms `TEAM_EVENT_INDEX`, returns top `20`.
   - Miss & `cursorId != null`: queries MySQL `20` non-deleted IDs `< cursorId` without mutating ZSET.
3. **Batch hydration (`getEvents`):** `getEventsBatch` -> Map pool -> MySQL `fetchEventBatchByEventId(teamId, missingIds)` -> `saveEventBatch`, filtering out `DELETED`.
4. Maps non-deleted `CacheEvent` records to `List<EventResponse>`.

### 5.2 Create & Delete Event
- **Create (`CreateEventService`):** `@Valid` validates title/time window -> `accessGuard.requireTeamWriter` -> saves `Event(status="DEFAULT")` -> dispatches `CREATE_EVENT` to `/topic/team.{teamId}` -> `afterCommit()` calls `eventRedisDao.saveEvent(teamId, cacheEvent)` (`EVENT_DATA` + Lua `ADD_IF_EXISTS_SCRIPT` with `MAX_INDEX_SIZE = 500`).
- **Delete (`DeleteEventService`):** `accessGuard.requireTeamWriter` + same-team/non-deleted/creator-or-admin checks -> sets `status="DELETED"` -> dispatches `DELETE_EVENT` to `/topic/team.{teamId}` -> `afterCommit()` calls `eventRedisDao.deleteEvent(teamId, eventId)` which deletes `EVENT_DATA` and `ZREM`s `eventId` from `TEAM_EVENT_INDEX`.

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

| Service | Event Type | Destination | Payload (`EventPayload`) |
| :--- | :--- | :--- | :--- |
| `CreateEventService` | `CREATE_EVENT` | `/topic/team.{teamId}` | `eventId`, `title`, `content`, `createAt`, `startTime`, `endTime`, `status="DEFAULT"` |
| `DeleteEventService` | `DELETE_EVENT` | `/topic/team.{teamId}` | `eventId`, `status="DELETED"` |
