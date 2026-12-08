# Module: Event (`event`)

> **Scope:** Team events listing (`limit = 20`), creation, and soft-deletion backed by `EventRedisDao` and MySQL `event`.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/EventController.java` | `/api/v1/teams/{teamId}/events` endpoints (`GET`, `POST`, `DELETE`) |
| Services | `service/event/CreateEventService.java`, `ReadEventService.java`, `DeleteEventService.java` | Team event CRUD, inline auth/validation guards, cache synchronization, and realtime broadcast |
| Providers | `TeamProvider`, `UserProvider`, `MembershipProvider`, `TeamPermission` | Active-team lookup, user/membership ownership verification, and admin checks |
| Cache DAO | `infrastructure/cache/EventRedisDao.java` | `TEAM_EVENT_INDEX` ZSET and `EVENT_DATA` cache read/write/invalidation |
| Cache Model | `infrastructure/cache/models/CacheEvent.java` | 1:1 flat mirror of `event` table (`eventId`, `title`, `content`, `status`, `createBy`, `createAt`, `startTime`, `endTime`, `teamId`) |
| Repository | `repository/implementation/EventRepository.java` | `getIndexByTeamIdAndCursorId`, `fetchEventBatchByEventId` |
| Entity | `models/Event.java` | MySQL `event` table: `KEY idx_event_team_id_status (team_id, event_id, status)` |

---

## 2. REST API Contract

Base path: `/api/v1/teams/{teamId}/events`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/events` | No | `X-User-Id`, `X-Membership-Id` *(bound `required = false` so service returns HTTP `400`)* | `?cursorId={snowflakeId}` (optional) | `200 OK` -> `List<EventResponse>` (page size `20`) |
| `POST` | `/api/v1/teams/{teamId}/events` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | `CreateEventRequest(title, content, startTime, endTime)` | `201 Created` |
| `DELETE` | `/api/v1/teams/{teamId}/events/{eventId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | — | `200 OK` |

---

## 3. Redis Keys & Cache Strategy (`EventRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Cap (`MAX_INDEX_SIZE`) |
| :--- | :--- | :--- | :--- | :---: |
| `TEAM_EVENT_INDEX` | `peacockxt:team:{teamId}:event_index` | `ZSET` (`String` `%019d`, `score=0.0`) | `3 days` (+ jitter) | `500` |
| `EVENT_DATA` | `peacockxt:event:{eventId}` | `VALUE` (`CacheEvent`) | `7 days` (+ jitter) | — |

---

## 4. Authorization & Validation Rules

*(Self-contained validation guards live in each Event service and throw `BusinessLogicException` -> HTTP `400`.)*

- **Read (`ReadEventService.validateReadAccess`):**
  - Team must exist and `status != "DELETED"` (fetches `CacheTeam` directly instead of `hasTeam()`).
  - `X-User-Id` and `X-Membership-Id` are required; membership must exist with `membership.userId == userId` and `membership.teamId == teamId`.
- **Create (`CreateEventService.validateCreate`):**
  - `title` must not be null or blank.
  - `startTime` and `endTime` are required and `endTime.isAfter(startTime)` must hold.
  - Team must exist and `status != "DELETED"`.
  - Caller user must exist (`UserProvider`), `X-Membership-Id` must resolve to a membership matching `(userId, teamId)`, and role must `!= "READER"`.
- **Delete (`DeleteEventService.deleteEvent`):**
  - Team must exist and `status != "DELETED"`.
  - Caller user must exist, membership must match `(userId, teamId)`, and role must `!= "READER"`.
  - Event must exist, belong to the URL path `teamId` (`teamId.equals(event.getTeamId())`), and not already be `DELETED` (blocks duplicate `DELETE_EVENT` broadcasts).
  - Caller must be either the event creator (`userId.equals(event.getCreateBy())`) or a Team Admin (`teamPermission.isTeamAdmin(membershipId, userId)`).

---

## 5. Internal Execution Flows

### 5.1 Read Events (`ReadEventService.readEvent`)
- Constants: `PAGE_SIZE = 20`, `DEFAULT_LIMIT = 500`.
1. Validates active team and caller membership ownership via `validateReadAccess(teamId, userId, membershipId)`.
2. **Index lookup (`getEventIds`):**
   - `eventRedisDao.getEventIdsBeforeCursor(teamId, cursorId, 20)`.
   - Miss & `cursorId == null`: queries MySQL top `500` non-deleted event IDs (using `idx_event_team_id_status`), warms `TEAM_EVENT_INDEX`, returns top `20`.
   - Miss & `cursorId != null`: queries MySQL `20` non-deleted IDs `< cursorId` without mutating ZSET.
3. **Batch hydration (`getEvents`):** `getEventsBatch` -> Map pool -> MySQL `fetchEventBatchByEventId(teamId, missingIds)` -> `saveEventBatch`, filtering out `DELETED`.
4. Maps non-deleted `CacheEvent` records to `List<EventResponse>`.

### 5.2 Create & Delete Event
- **Create (`CreateEventService`):** Validates input/time window, active team, and non-`READER` team membership -> saves `Event(status="DEFAULT")` -> dispatches `CREATE_EVENT` to `/topic/team.{teamId}` -> `afterCommit()` calls `eventRedisDao.saveEvent(teamId, cacheEvent)` (`EVENT_DATA` + Lua `ADD_IF_EXISTS_SCRIPT` with `MAX_INDEX_SIZE = 500`).
- **Delete (`DeleteEventService`):** Validates active team, non-`READER` team membership, same-team non-deleted event, and creator/Team-Admin permission -> sets `status="DELETED"` -> dispatches `DELETE_EVENT` to `/topic/team.{teamId}` -> `afterCommit()` calls `eventRedisDao.deleteEvent(teamId, eventId)` which deletes `EVENT_DATA` and `ZREM`s `eventId` from `TEAM_EVENT_INDEX`.

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

| Service | Event Type | Destination | Payload (`EventPayload`) |
| :--- | :--- | :--- | :--- |
| `CreateEventService` | `CREATE_EVENT` | `/topic/team.{teamId}` | `eventId`, `title`, `content`, `createAt`, `startTime`, `endTime`, `status="DEFAULT"` |
| `DeleteEventService` | `DELETE_EVENT` | `/topic/team.{teamId}` | `eventId`, `status="DELETED"` |
