# Module: Channel (`channel`)

> **Scope:** Team channel CRUD, 64-bit cursor-paginated channel listing, and cascading message-index cleanup when a channel is soft-deleted.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/ChannelController.java` | `/api/v1/teams/{teamId}/channels` endpoints |
| Services | `service/channel/CreateChannelService.java`, `ReadChannelService.java`, `UpdateChannelService.java`, `DeleteChannelService.java` | Use-case flows |
| Access Guard | `security/guard/AccessGuard.java` | `requireTeamMember`, `requireTeamWriter` (strictly enforces active team & `ACTIVE` membership) |
| Pure Provider | `service/provider/ChannelProvider.java` | Read-only cached `findById(channelId)` and `toCacheChannel` mapper |
| Cache DAO | `infrastructure/cache/TeamChannelRedisDao.java`, `MessageRedisDao.java` | `TEAM_CHANNELS` ZSET, `CHANNEL_INFO`, and child `CHANNEL_MSG_INDEX` deletion |
| Cache Model | `infrastructure/cache/models/CacheChannel.java` | 1:1 flat mirror of `channel` table |
| Repository | `repository/implementation/ChannelRepository.java` | `getChannelByChannelId`, `getIndexByChannelIdAndCursorId`, `getChannelsByChannelIdIn` |
| Entity | `models/Channel.java` | MySQL `channel` table: `KEY idx_channel_team_id_status (team_id, channel_id, status)` |

---

## 2. REST API Contract

Base path: `/api/v1/teams/{teamId}/channels`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/channels` | No | `X-User-Id` *(optional `X-Membership-Id` ignored)* | `?cursorId={snowflakeId}` (optional) | `200 OK` -> `List<ChannelResponse>` (page size `40`) |
| `POST` | `/api/v1/teams/{teamId}/channels` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `CreateChannelRequest(name, description)` | `201 Created` |
| `PUT` | `/api/v1/teams/{teamId}/channels/{channelId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `UpdateChannelRequest(name, description)` | `200 OK` |
| `DELETE` | `/api/v1/teams/{teamId}/channels/{channelId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | — | `204 No Content` |

---

## 3. Redis Keys & Cache Strategy (`TeamChannelRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Cap (`MAX_INDEX_SIZE`) |
| :--- | :--- | :--- | :--- | :---: |
| `TEAM_CHANNELS` | `peacockxt:team:{teamId}:channels` | `ZSET` (`String` `%019d`, `score=0.0`) | `7 days` (+ jitter) | `500` |
| `CHANNEL_INFO` | `peacockxt:channel:{channelId}:info` | `VALUE` (`CacheChannel`) | `7 days` (+ jitter) | — |

---

## 4. Authorization Rules

*(Team access and `READER` checks delegate to `AccessGuard`; channel-level invariants live locally in each service.)*

- **Read (`ReadChannelService`):** `accessGuard.requireTeamMember(userId, teamId)` (`404` if team missing/deleted; `403` for non-member, `PENDING`, or `DELETED` membership).
- **Create (`CreateChannelService`):** `@Valid` rejects blank `name` (`400 VALIDATION_ERROR`); `accessGuard.requireTeamWriter(userId, teamId)` (`403` for `READER`, `PENDING`, `DELETED`, or non-member).
- **Update (`UpdateChannelService`):** `@Valid` rejects blank `name` (`400`); `accessGuard.requireTeamWriter(userId, teamId)` (`403`); verifies channel exists & belongs to `teamId` (`404 NOT_FOUND`), `channel.status != "DELETED"` (`409 CONFLICT`), and caller is `channel.createBy == userId` or `TeamRole.isTeamAdmin(role)` (`403 FORBIDDEN`).
- **Delete (`DeleteChannelService`):** `accessGuard.requireTeamWriter(userId, teamId)` (`403`); verifies channel exists & belongs to `teamId` (`404 NOT_FOUND`), `channel.status != "DELETED"` (`409 CONFLICT`), and caller is `channel.createBy == userId` or `TeamRole.isTeamAdmin(role)` (`403 FORBIDDEN`).

---

## 5. Internal Execution Flows

### 5.1 Read Channels (`ReadChannelService.readChannels`)
- Constants: `limit = 40`, `cacheLimit = 500`.
1. Validates team and membership ownership.
2. **Index lookup (`getChannelIds`):**
   - Queries `teamChannelRedisDao.getChannelIdsBeforeCursor(teamId, cursorId, 40)` (`ZREVRANGE` if `cursorId == null`, `ZREVRANGEBYLEX` otherwise).
   - If non-empty -> returns cached IDs directly (zero MySQL index SQL).
   - If empty & `cursorId == null` -> queries MySQL `getIndexByChannelIdAndCursorId(teamId, Long.MAX_VALUE, PageRequest(0, 500))` (uses `idx_channel_team_id_status`, filters `status != 'DELETED'`), warms `TEAM_CHANNELS` via `saveChannelIndexesBatch`, returns top `40`.
   - If empty & `cursorId != null` -> queries MySQL for `40` IDs `< cursorId` without mutating the ZSET.
3. **Batch hydration (`getChannels`):** `multiGetChannelInfo` -> fetches misses via `getChannelsByChannelIdIn` -> writes misses via `multiSetChannelInfo`.
4. Builds `ChannelResponse` list skipping any entry with `status == "DELETED"`.

### 5.2 Create Channel (`CreateChannelService.createChannel`)
1. Validates membership belongs to `(userId, teamId)` and role `!= "READER"`.
2. Persists `Channel` with Snowflake ID and `status = "DEFAULT"` in MySQL.
3. Calls `localEventDispatcher.dispatchToRabbitMQ(CREATE_CHANNEL -> /topic/team.{teamId})`.
4. On `afterCommit()`:
   - Calls `teamChannelRedisDao.addChannelToTeam(teamId, channelId)` (Lua `ADD_IF_EXISTS_SCRIPT` — cold-cache safe).
   - Calls `teamChannelRedisDao.saveChannelInfo(channelId, cacheChannel)`.

### 5.3 Update Channel (`UpdateChannelService.updateChannel`)
1. Validates membership, cross-team ownership (`channel.teamId == teamId`), non-`DELETED` channel status, and RBAC/creator permission; updates `name`, `description`, `updateBy`, `updateAt`, `status = "EDITED"` in MySQL.
2. Dispatches `UPDATE_CHANNEL` to `/topic/team.{teamId}` (after commit).
3. On `afterCommit()`: evicts `CHANNEL_INFO` via `deleteChannelInfo(channelId)`.

### 5.4 Delete Channel (`DeleteChannelService.deleteChannel`)
1. Validates membership, cross-team ownership (`channel.teamId == teamId`), non-`DELETED` channel status, and RBAC/creator permission; sets `status = "DELETED"`, `updateBy`, `updateAt` in MySQL (soft-delete).
2. Dispatches `DELETE_CHANNEL` to `/topic/team.{teamId}` (after commit).
3. On `afterCommit()` (all via `safeInvalidate`):
   - `teamChannelRedisDao.deleteChannelInfo(channelId)` (`DEL CHANNEL_INFO`)
   - `teamChannelRedisDao.removeChannelIndexFromTeam(teamId, channelId)` (`ZREM TEAM_CHANNELS`)
   - `messageRedisDao.deleteChannelMsgIndex(channelId)` (`DEL CHANNEL_MSG_INDEX` — prevents orphan message index)

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

| Service | Event Type | Destination | Payload (`ChannelPayload`) |
| :--- | :--- | :--- | :--- |
| `CreateChannelService` | `CREATE_CHANNEL` | `/topic/team.{teamId}` | `channelId`, `name`, `description`, `status`, `createAt`, `teamId` |
| `UpdateChannelService` | `UPDATE_CHANNEL` | `/topic/team.{teamId}` | `channelId`, `name`, `description`, `status`, `teamId` |
| `DeleteChannelService` | `DELETE_CHANNEL` | `/topic/team.{teamId}` | `channelId`, `teamId`, `status="DELETED"` |

---

## 7. Known Caveats & Invariants

- Individual `MESSAGE_DATA` keys belonging to a deleted channel are not scanned/deleted; they expire via their 7-day TTL, while `AccessGuard.requireChannelAccess` immediately rejects reads/writes against a `DELETED` channel with `404 NOT_FOUND`.
