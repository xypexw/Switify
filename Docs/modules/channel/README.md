# Module: Channel (`channel`)

> **Scope:** Team channel CRUD, 64-bit cursor-paginated channel listing, and cascading message-index cleanup when a channel is soft-deleted.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/ChannelController.java` | `/api/v1/teams/{teamId}/channels` endpoints |
| Services | `service/channel/CreateChannelService.java`, `ReadChannelService.java`, `UpdateChannelService.java`, `DeleteChannelService.java` | Use-case flows |
| Provider | `service/provider/ChannelProvider.java` | Read-through `getChannel(channelId)` and `hasChannel(channelId)` |
| Cache DAO | `infrastructure/cache/TeamChannelRedisDao.java`, `MessageRedisDao.java` | `TEAM_CHANNELS` ZSET, `CHANNEL_INFO`, and child `CHANNEL_MSG_INDEX` deletion |
| Cache Model | `infrastructure/cache/models/CacheChannel.java` | 1:1 flat mirror of `channel` table |
| Repository | `repository/implementation/ChannelRepository.java` | `getChannelByChannelId`, `getIndexByChannelIdAndCursorId`, `getChannelsByChannelIdIn` |
| Entity | `models/Channel.java` | MySQL `channel` table: `KEY idx_channel_team_id_status (team_id, channel_id, status)` |

---

## 2. REST API Contract

Base path: `/api/v1/teams/{teamId}/channels`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/channels` | No | `X-User-Id`, `X-Membership-Id` | `?cursorId={snowflakeId}` (optional) | `200 OK` -> `List<ChannelResponse>` (page size `40`) |
| `POST` | `/api/v1/teams/{teamId}/channels` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | `CreateChannelRequest(name, description)` | `201 Created` |
| `PUT` | `/api/v1/teams/{teamId}/channels/{channelId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | `UpdateChannelRequest(name, description)` | `200 OK` |
| `DELETE` | `/api/v1/teams/{teamId}/channels/{channelId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id`, `X-Membership-Id` | — | `204 No Content` |

---

## 3. Redis Keys & Cache Strategy (`TeamChannelRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Cap (`MAX_INDEX_SIZE`) |
| :--- | :--- | :--- | :--- | :---: |
| `TEAM_CHANNELS` | `peacockxt:team:{teamId}:channels` | `ZSET` (`String` `%019d`, `score=0.0`) | `7 days` (+ jitter) | `500` |
| `CHANNEL_INFO` | `peacockxt:channel:{channelId}:info` | `VALUE` (`CacheChannel`) | `7 days` (+ jitter) | — |

---

## 4. Authorization Rules

*(Authorization checks live inline in each Channel service.)*

- **Read (`ReadChannelService`):** Team exists and `status != "DELETED"` (`TeamProvider`), membership exists (`MembershipProvider`), `membership.teamId == teamId`, `membership.userId == userId`.
- **Create (`CreateChannelService`):** Membership exists, `membership.userId == userId`, `membership.teamId == teamId`, and role `!= "READER"`.
- **Update (`UpdateChannelService`):** Membership exists, `membership.userId == userId`, `membership.teamId == teamId`, channel exists, `teamId.equals(channel.getTeamId())` (cross-team IDOR guard), `channel.status != "DELETED"` (prevents tombstone resurrection), role `!= "READER"`, and caller is `channel.createBy == userId`, `"OWNER"`, or `"ADMIN"`.
- **Delete (`DeleteChannelService`):** Membership exists, `membership.userId == userId`, `membership.teamId == teamId`, channel exists, `teamId.equals(channel.getTeamId())` (cross-team IDOR & Redis ZSET sync guard), `channel.status != "DELETED"` (prevents duplicate `DELETE_CHANNEL` broadcasts), role `!= "READER"`, and caller is `channel.createBy == userId`, `"OWNER"`, or `"ADMIN"`.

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

- Individual `MESSAGE_DATA` keys belonging to a deleted channel are not scanned/deleted; they expire via their 7-day TTL, while `MessagePolicy` immediately rejects reads/writes against a `DELETED` channel.
