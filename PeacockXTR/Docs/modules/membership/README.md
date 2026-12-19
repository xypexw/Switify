# Module: Membership & RBAC (`membership`)

> **Scope:** 3-state team-user membership lifecycle (`ACTIVE`, `PENDING`, `DELETED`), self-service Join Team (`PUBLIC` -> `ACTIVE`, `PRIVATE` -> `PENDING`), Admin/Owner approval workflow, soft delete with in-place `UNIQUE(user_id, team_id)` reactivation, RBAC role enforcement (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`), bidirectional active indexing, and Redis-cached O(1) `(userId, teamId)` lookup.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/MembershipController.java` | Team & user membership endpoints under `/api/v1` (including `/join`, `/pending`, `/{membershipId}/approve`) |
| Services | `service/membership/CreateMembershipService.java`, `ReadMembershipService.java`, `UpdateMembershipService.java`, `DeleteMembershipService.java` | Lifecycle use-cases, join/approve flows, soft delete & bulk team-delete cascade |
| Access Guard | `security/guard/AccessGuard.java` | Centralized `requireTeamMember`, `requireTeamWriter`, `requireTeamAdmin`, `requireActiveCaller`, `requireActiveTargetUser`, `requireActiveTeam` |
| Pure Provider | `service/provider/MembershipProvider.java` | Read-only cached `findById(membershipId)` and `findByUserAndTeam(userId, teamId)` + `toCacheMembership` mapper |
| Constants | `models/constant/MembershipStatus.java`, `TeamRole.java`, `TeamType.java` | `ACTIVE`/`PENDING`/`DELETED`, role hierarchy & assignable roles, `PUBLIC`/`PRIVATE` team type |
| Cache DAO | `infrastructure/cache/MembershipRedisDao.java` | `MBS_INFO`, `USER_TEAM_MBS`, `MBS_IN_TEAMS` (Active Set), `USER_MBS` (Active Set) |
| Cache Model | `infrastructure/cache/models/CacheMembership.java` | 1:1 flat mirror of `membership` table (includes `status`) |
| Repository | `repository/implementation/MembershipRepository.java` | Active-filtered ID/batch queries, `findByUserIdAndTeamId` (raw), `findByTeamIdAndStatus`, `findNonDeletedByTeamId`, `countByTeamIdAndRoleAndStatus`, `softDeleteAllByTeamId` |
| Entity | `models/Membership.java` | MySQL `membership` table: `UNIQUE uk_membership_user_team (user_id, team_id)`, `KEY idx_membership_team_user (team_id, user_id)`, `KEY idx_membership_team_status (team_id, status)` |

---

## 2. REST API Contract

Base path: `/api/v1`

| Method | Path | `@Idempotent` | Required Headers | Request | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/teams/{teamId}/memberships` | No | `X-User-Id` | — | `200 OK` -> `List<MembershipResponse>` *(ACTIVE members only; caller must be ACTIVE member)* |
| `GET` | `/api/v1/teams/{teamId}/memberships/pending` | No | `X-User-Id` | — | `200 OK` -> `List<MembershipResponse>` *(PENDING requests; **ADMIN / OWNER only**)* |
| `GET` | `/api/v1/users/me/memberships` | No | `X-User-Id` | — | `200 OK` -> `List<MembershipResponse>` *(caller's ACTIVE memberships only)* |
| `GET` | `/api/v1/teams/{teamId}/memberships/me` | No | `X-User-Id` | — | `200 OK` -> `MembershipResponse` *(403 if PENDING/DELETED/non-member)* |
| `POST` | `/api/v1/teams/{teamId}/memberships/join` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | — | `201 Created` -> `MembershipResponse` (`ACTIVE` for `PUBLIC` team, `PENDING` for `PRIVATE` team) |
| `POST` | `/api/v1/teams/{teamId}/memberships` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | `CreateMembershipRequest(targetUserId, role)` | `201 Created` -> `MembershipResponse` *(**ADMIN / OWNER only**; adds `ACTIVE` or reactivates/promotes `DELETED`/`PENDING`)* |
| `PUT` | `/api/v1/teams/{teamId}/memberships/{membershipId}/approve` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | — | `200 OK` -> `MembershipResponse` *(**ADMIN / OWNER only**; `PENDING -> ACTIVE`)* |
| `PUT` | `/api/v1/teams/{teamId}/memberships/{membershipId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | `UpdateMembershipRequest(role)` | `200 OK` *(**ADMIN / OWNER only**; ACTIVE non-OWNER target)* |
| `DELETE` | `/api/v1/teams/{teamId}/memberships/{membershipId}` | **Yes** | `X-Idempotency-Key`, `X-User-Id` *(optional `X-Membership-Id` ignored)* | — | `200 OK` *(soft delete -> `DELETED`; self leave/cancel or ADMIN/OWNER kick/reject)* |

`MembershipResponse`: `{ membershipId, userId, teamId, role, status }`.

---

## 3. Redis Keys & Cache Strategy (`MembershipRedisDao`)

| `RedisKey` | Pattern | Type | Template | Base TTL | Notes |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `MBS_INFO` | `peacockxt:mbs:{membershipId}:info` | `VALUE` (`CacheMembership`) | `membershipRedisTemplate` | `30 days` (+ jitter) | Hydrated by `MembershipProvider.findById` & batch loader |
| `USER_TEAM_MBS` | `peacockxt:mbs:u:{userId}:t:{teamId}` | `VALUE` (`CacheMembership`) | `membershipRedisTemplate` | `7 days` (+ jitter) | Primary O(1) lookup backing `AccessGuard` & `ReadTeamService` |
| `MBS_IN_TEAMS` | `peacockxt:teams:{teamId}:mbs` | `SET` (`Long` membershipId) | `longRedisTemplate` | `7 days` (+ jitter) | **ACTIVE memberships only** (never contains `PENDING`/`DELETED`) |
| `USER_MBS` | `peacockxt:user:{userId}:mbs` | `SET` (`Long` membershipId) | `longRedisTemplate` | `7 days` (+ jitter) | **ACTIVE memberships only** (never contains `PENDING`/`DELETED`) |

---

## 4. 3-State Lifecycle & RBAC Roles

```mermaid
stateDiagram-v2
    [*] --> ACTIVE : Join PUBLIC team / Admin direct add / Team creator (OWNER)
    [*] --> PENDING : Join PRIVATE team
    PENDING --> ACTIVE : PUT /approve (ADMIN or OWNER) / Admin direct add
    PENDING --> DELETED : DELETE (self cancel or ADMIN/OWNER reject)
    ACTIVE --> DELETED : DELETE (self leave, ADMIN/OWNER kick, or Team deleted)
    DELETED --> ACTIVE : Re-join PUBLIC team / Admin direct add (same row reactivated)
    DELETED --> PENDING : Re-join PRIVATE team (same row reactivated)
```

- **Canonical Roles (`TeamRole`):** `OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`.
- **Assignable Roles (`TeamRole.normalizeAssignable`):** `ADMIN`, `LEADER`, `MEMBER`, `READER` (`OWNER` cannot be assigned via `POST`/`PUT` -> `400 VALIDATION_ERROR`).
- **Admin Privilege (`TeamRole.isTeamAdmin`):** `OWNER` or `ADMIN` with `status == ACTIVE` in the target team.
- **Strict `PENDING` Enforcement:** `AccessGuard.requireTeamAccess(userId, teamId)` immediately rejects `PENDING` memberships (`403 FORBIDDEN`: `"Your membership is pending approval"`) and `DELETED` memberships (`403 FORBIDDEN`: `"You are not an active member of this team"`) across all team endpoints, storage endpoints, and WebSocket handshakes.

---

## 5. Internal Execution Flows

### 5.1 Self-Service Join Team (`CreateMembershipService.joinTeam`)
1. Validates `accessGuard.requireActiveCaller(userId)` (`401`/`403`) and `CacheTeam team = accessGuard.requireActiveTeam(teamId)` (`404`).
2. Determines target status from `team.getType()`: `TeamType.PUBLIC` -> `ACTIVE`, `TeamType.PRIVATE` -> `PENDING`.
3. Queries raw `membershipRepository.findByUserIdAndTeamId(userId, teamId)`:
   - If `ACTIVE` -> throws `409 CONFLICT` (`"You are already an active member of this team"`).
   - If `PENDING` -> throws `409 CONFLICT` (`"Your join request is already pending approval"`).
   - If `DELETED` -> **reactivates existing row in-place** (sets `role = MEMBER`, `status = targetStatus`, refreshes `joinedAt` & `updatedAt`, preserving `membershipId` without colliding with `uk_membership_user_team`).
   - Otherwise -> inserts new `Membership` with Snowflake ID and `role = MEMBER`.
4. On `afterCommit()`: caches `MBS_INFO` and `USER_TEAM_MBS`. Adds `membershipId` to `MBS_IN_TEAMS` and `USER_MBS` **only if** `targetStatus == ACTIVE` and the respective index Set key already exists.

### 5.2 Admin Add Member (`CreateMembershipService.createMembership`)
1. Enforces `accessGuard.requireTeamAdmin(adminUserId, teamId)` (`403`), normalizes assignable `role` (`400`), and verifies `accessGuard.requireActiveTargetUser(targetUserId)` (`404`/`403`).
2. Queries raw `findByUserIdAndTeamId(targetUserId, teamId)`:
   - If already `ACTIVE` -> `409 CONFLICT`.
   - If `DELETED` or `PENDING` -> reactivates/promotes existing row to `ACTIVE` with the requested `role`.
   - Otherwise -> inserts new `ACTIVE` row.
3. On `afterCommit()`: writes `MBS_INFO`, `USER_TEAM_MBS`, and updates warm `MBS_IN_TEAMS` / `USER_MBS` sets.

### 5.3 List & Approve Pending Requests (`ReadMembershipService` / `UpdateMembershipService`)
- **`getPendingTeamMemberships(requesterId, teamId)`:** Enforces `accessGuard.requireTeamAdmin(requesterId, teamId)`, then queries MySQL `findByTeamIdAndStatus(teamId, "PENDING")` (backed by `idx_membership_team_status`).
- **`approveMembership(teamId, targetMembershipId, approverId)`:**
  1. Enforces `accessGuard.requireTeamAdmin(approverId, teamId)` (`403` for `LEADER`/`MEMBER`/`READER`, outsiders, `PENDING` users, or admins of other teams).
  2. Loads target row, verifies `teamId.equals(target.getTeamId())` (`404`) and `PENDING` status (`409` if already `ACTIVE` or `DELETED`).
  3. Updates `status = "ACTIVE"`, `joinedAt = now`, `updatedAt = now`, saves to MySQL.
  4. On `afterCommit()`: updates `MBS_INFO` and `USER_TEAM_MBS`, and adds `membershipId` to warm `MBS_IN_TEAMS` / `USER_MBS` sets.

### 5.4 Read Active Memberships (`ReadMembershipService`)
- `getSingleMembership(userId, teamId)`: Delegates directly to `accessGuard.requireTeamMember(userId, teamId)` (returns `403` if `PENDING`/`DELETED`/non-member).
- `getTeamMemberships(requesterId, teamId)`: Enforces `accessGuard.requireTeamMember(requesterId, teamId)`, reads `MBS_IN_TEAMS` (falling back to active-only `findMembershipIdsByTeamId`), and batch-hydrates active `CacheMembership` entries.
- `getMemberMemberships(userId)`: Enforces `accessGuard.requireActiveCaller(userId)`, reads `USER_MBS` (falling back to active-only `findMembershipIdsByUserId`), and batch-hydrates active entries.

### 5.5 Update Role (`UpdateMembershipService.updateMembership`)
1. Enforces `accessGuard.requireTeamAdmin(updaterId, teamId)` and valid assignable role (`400`).
2. Loads target membership, verifies same team (`404`), `ACTIVE` status (`409` if `PENDING`/`DELETED`), and target is not `OWNER` (`403`: `"Cannot modify team owner role"`).
3. Updates `role` & `updatedAt` in MySQL; on `afterCommit()` evicts both `MBS_INFO` and `USER_TEAM_MBS`.

### 5.6 Soft Delete Membership (`DeleteMembershipService`)
- **`deleteMembership(teamId, targetMembershipId, requesterId)`:**
  1. Verifies authenticated caller, active team, same-team target (`404`), and non-`DELETED` status (`409`).
  2. If `requesterId != target.userId`: enforces `accessGuard.requireTeamAdmin(requesterId, teamId)` and blocks removing an active `OWNER` (`403`).
  3. If self-leave on an active `OWNER`: verifies `countByTeamIdAndRoleAndStatus(teamId, "OWNER", "ACTIVE") > 1`; rejects sole `OWNER` leaving with `409 CONFLICT` (`"Last team owner cannot leave; delete the team instead"`).
  4. Sets `status = "DELETED"`, `updatedAt = now` in MySQL; on `afterCommit()` evicts `MBS_INFO`, `USER_TEAM_MBS`, and removes `membershipId` from warm `MBS_IN_TEAMS` / `USER_MBS` sets.
- **`softDeleteTeamMemberships(teamId)`** *(invoked by `DeleteTeamService`)*: Fetches all non-deleted rows via `findNonDeletedByTeamId(teamId)`, executes bulk update `softDeleteAllByTeamId(teamId, now)`, and on `afterCommit()` batch-evicts `MBS_INFO`, `USER_TEAM_MBS`, per-user `USER_MBS` entries, and `MBS_IN_TEAMS`.

---

## 6. Realtime Event Contract (RabbitMQ / WebSocket)

- **Published Events:** None currently dispatched by Membership services.

---

## 7. Known Caveats & Invariants

- **Unpaginated Lists:** `getTeamMemberships`, `getPendingTeamMemberships`, and `getMemberMemberships` return full lists (no cursor pagination).
- **Cold-Cache Set Check:** `CreateMembershipService` and `UpdateMembershipService.approveMembership` check `hasMembershipIndex*Key` before calling `addMembershipToTeam`/`addMembershipToUser` as two Redis round-trips rather than an atomic Lua script inside `MembershipRedisDao`. Callers must never add IDs to `MBS_IN_TEAMS`/`USER_MBS` without checking existence first, and must never add `PENDING` or `DELETED` IDs to those Sets.
- **Unique Key Integrity:** Never hard-delete memberships on normal kick/leave/team-delete; always transition `status -> DELETED` so reactivation preserves `uk_membership_user_team` cleanly.
