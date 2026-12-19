# Module: Team (`team`)

> **Scope:** Team creation (auto-bootstrapping creator `ACTIVE` `OWNER` membership), `PUBLIC`/`PRIVATE` visibility type enforcement, single & bulk team reads with strict `PENDING` filtering, team metadata updates, and soft-deletion with cross-module cache & membership soft-delete cascade.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/TeamController.java` | `/api/v1/teams` single read, bulk read, create, update, delete |
| Services | `service/team/CreateTeamService.java`, `ReadTeamService.java`, `UpdateTeamService.java`, `DeleteTeamService.java` | Use-case logic & `@Transactional` boundaries |
| Access Guard | `security/guard/AccessGuard.java` | `requireActiveCaller`, `requireTeamAccess` (rejects `PENDING`/`DELETED`), `requireTeamAdmin` |
| Pure Provider | `service/provider/TeamProvider.java` | Read-only cached `findById(teamId)` and static `toCacheTeam` mapper |
| Constants | `models/constant/TeamType.java`, `EntityStatus.java` | Canonical `PUBLIC` / `PRIVATE` parsing and `DEFAULT`/`UPDATED`/`DELETED` statuses |
| Cache DAO | `infrastructure/cache/TeamChannelRedisDao.java` | `TEAM_INFO` single/batch ops + team channel index cleanup |
| Cascade Services/DAOs | `DeleteMembershipService`, `PostRedisDao`, `EventRedisDao`, `EmojiRedisDao` | Invoked by `DeleteTeamService` to soft-delete memberships and purge child Redis indexes |
| Cache Model | `infrastructure/cache/models/CacheTeam.java` | 1:1 flat mirror of `team` table |
| Repository | `repository/implementation/TeamRepository.java` | `getTeamByTeamId`, `getTeamsByTeamIds` |
| Entity | `models/Team.java` | MySQL `team` table (`idx_team_name` on `name`) |

---

## 2. REST API Contract

Base path: `/api/v1/teams`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/teams` | No | `X-User-Id` *(bound `required = false`; service returns `401` if missing)* | `?teamIds=1,2,3` (max `100`) | `200 OK` -> `List<TeamResponse>` *(filters out non-member, `PENDING`, `DELETED` memberships, and deleted teams)* |
| `GET` | `/api/v1/teams/{teamId}` | No | `X-User-Id` *(bound `required = false`; service returns `401` if missing)* | — | `200 OK` -> `TeamResponse` *(`403` for non-member/`PENDING`/`DELETED`, `404` for deleted/unknown team)* |
| `POST` | `/api/v1/teams` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | `CreateTeamRequest(name, description, type)` | `201 Created` |
| `PUT` | `/api/v1/teams/{teamId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | `UpdateTeamRequest(description, type)` | `200 OK` |
| `DELETE` | `/api/v1/teams/{teamId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-User-Role` ignored)* | — | `200 OK` |

- **`team.type` (`TeamType`):** Strictly `PUBLIC` or `PRIVATE` (case-insensitive input normalized to uppercase; defaults to `PUBLIC` if blank on create; invalid values return `400 VALIDATION_ERROR`).

---

## 3. Redis Keys & Cache Strategy

| `RedisKey` | Pattern | Type | Base TTL | Operations |
| :--- | :--- | :--- | :--- | :--- |
| `TEAM_INFO` | `peacockxt:team:{teamId}:info` | `VALUE` (`CacheTeam`) | `3 days` (+ jitter) | Single get/set/delete + `multiGet` / `RedisBatch.multiSetWithTtl` |

---

## 4. Authorization & Validation Rules

- **Single Read (`ReadTeamService.getTeamById`):** Delegates to `accessGuard.requireTeamAccess(userId, teamId)` — returns `401` if unauthenticated, `404` if team is missing or `DELETED`, and `403 FORBIDDEN` if the caller is a non-member, `PENDING`, or `DELETED`.
- **Bulk Read (`ReadTeamService.getTeamForBulkAPI`):** Calls `accessGuard.requireActiveCaller(userId)` (`401`/`403`), rejects `teamIds.size() > 100` (`400 VALIDATION_ERROR`), deduplicates non-null IDs via `LinkedHashSet`, **retains only team IDs where `membershipProvider.findByUserAndTeam(userId, id)` has `status == ACTIVE`** (silently excluding `PENDING`, `DELETED`, and foreign teams), skips `DELETED` teams, and never caches `DELETED` rows from MySQL.
- **Create (`CreateTeamService`):** `@Valid CreateTeamRequest` rejects blank `name` (`400 VALIDATION_ERROR`), validates `accessGuard.requireActiveCaller(userId)` (`401`/`403`), and validates `TeamType` (`PUBLIC` or `PRIVATE`, `400 VALIDATION_ERROR`).
- **Update (`UpdateTeamService`):** Enforces `accessGuard.requireTeamAdmin(userId, teamId)` (`404` if missing/deleted team, `403` if non-member/`PENDING`/non-admin), validates optional `type` against `TeamType` (`400`), and updates metadata.
- **Delete (`DeleteTeamService`):** Enforces `accessGuard.requireTeamAdmin(userId, teamId)` — completely ignores any client-supplied `X-User-Role` header to prevent spoofing.

---

## 5. Internal Execution Flows

### 5.1 Single & Bulk Read (`ReadTeamService`)
- **`getTeamById(userId, teamId)`:** Calls `accessGuard.requireTeamAccess(userId, teamId)` and maps the returned verified `CacheTeam` directly to `TeamResponse`.
- **`getTeamForBulkAPI(userId, teamIds)`:**
  1. Verifies active caller via `accessGuard.requireActiveCaller(userId)`; returns `[]` on empty list and rejects `> 100` IDs.
  2. Deduplicates non-null `teamIds` preserving order and keeps only IDs where `membershipProvider.findByUserAndTeam(userId, id)` is present and `MembershipStatus.isActive(m.getStatus())`.
  3. Calls `teamChannelRedisDao.getAllTeamInfo(uniqueIds)` (`MGET`) into `Map<Long, CacheTeam> teamMap`.
  4. Queries `teamRepository.getTeamsByTeamIds(missingIds)` for misses, skips `DELETED` rows (never writes `DELETED` rows to Redis), and batch-caches active teams via `teamChannelRedisDao.saveTeamInfoBatch(toCache)`.
  5. Returns ordered `List<TeamResponse>` skipping any `DELETED` entries.

### 5.2 Create Team (`CreateTeamService.createTeam`)

```mermaid
sequenceDiagram
    participant Ctrl as TeamController
    participant Svc as CreateTeamService
    participant Guard as AccessGuard
    participant DB as TeamRepository
    participant MBS as CreateMembershipService
    participant Disp as LocalEventDispatcher
    participant Redis as TeamChannelRedisDao

    Ctrl->>Svc: createTeam(userId, description, name, type)
    Svc->>Guard: requireActiveCaller(userId)
    Svc->>Svc: Parse TeamType (PUBLIC | PRIVATE)
    Svc->>DB: save(Team{snowflakeId, status="DEFAULT", type})
    Svc->>MBS: createOwnerMembership(userId, teamId)
    Svc->>Disp: dispatchToRabbitMQ(CREATE_TEAM -> /topic/team.{teamId})
    Note over DB,Redis: Transaction commits
    Disp-->>Disp: afterCommit -> publish CREATE_TEAM to RabbitMQ
    Svc-->>Redis: afterCommit -> saveTeamInfo(CacheTeam)
    MBS-->>MBS: afterCommit -> cache ACTIVE OWNER membership (MBS_INFO + USER_TEAM_MBS)
```

### 5.3 Update Team (`UpdateTeamService.updateTeamService`)
1. Enforces `accessGuard.requireTeamAdmin(userId, teamId)` and validates `TeamType` when `type` is provided.
2. Updates `description`, `type`, `status = "UPDATED"`, `updateBy`, `updateAt`, persists to MySQL, and dispatches `UPDATE_TEAM` to `/topic/team.{teamId}` via `LocalEventDispatcher`.
3. On `afterCommit()`, overwrites `TEAM_INFO` via `teamChannelRedisDao.saveTeamInfo(cacheTeam)`.

### 5.4 Delete Team & Cascade Purge (`DeleteTeamService.deleteTeam`)
1. Inside `@Transactional`: enforces `accessGuard.requireTeamAdmin(userId, teamId)`, sets `team.status = "DELETED"`, saves `Team`.
2. Calls `deleteMembershipService.softDeleteTeamMemberships(teamId)` — bulk soft-deletes all non-deleted team memberships (`status = "DELETED"`) in MySQL and registers `afterCommit` eviction of `MBS_INFO`, `USER_TEAM_MBS`, per-user `USER_MBS` entries, and `MBS_IN_TEAMS`.
3. Dispatches `DELETE_TEAM` to `/topic/team.{teamId}` via `LocalEventDispatcher` (fires `afterCommit()`).
4. Registers `afterCommit()` cascade cleanup on Redis:
   - `teamChannelRedisDao.deleteTeamInfo(teamId)` (`TEAM_INFO`)
   - `teamChannelRedisDao.removeAllChannelIndexesInTeam(teamId)` (`TEAM_CHANNELS`)
   - `postRedisDao.deleteTeamPostIndex(teamId)` (`TEAM_POST_INDEX`)
   - `eventRedisDao.deleteTeamEventIndex(teamId)` (`TEAM_EVENT_INDEX`)
   - `emojiRedisDao.deleteAllTeamEmojis(teamId)` (`TEAM_EMOJIS`)

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

| Service | Event Type | Destination (`WebsocketDestination`) | Currently Dispatched? |
| :--- | :--- | :--- | :---: |
| `CreateTeamService` | `CREATE_TEAM` | `/topic/team.{teamId}` | **Yes** |
| `UpdateTeamService` | `UPDATE_TEAM` | `/topic/team.{teamId}` | **Yes** |
| `DeleteTeamService` | `DELETE_TEAM` | `/topic/team.{teamId}` | **Yes** |

---

## 7. Known Caveats & Invariants

- `TeamProvider.findById(teamId)` is a pure data lookup and may return a `DELETED` row; always use `AccessGuard.requireActiveTeam(teamId)` or `requireTeamAccess(userId, teamId)` when enforcing active-team invariants.
- Child channels' message indexes (`CHANNEL_MSG_INDEX`) and posts' comment indexes (`POST_COMMENT_INDEX`) are not individually enumerated on team deletion; they expire naturally via their 3-day TTL while `AccessGuard` immediately blocks access once the parent team is `DELETED`.
