# ADR-008: Centralized `AccessGuard`, Pure Data Providers & 3-State Membership Lifecycle

- **Status:** Accepted
- **Date:** 2026-12-12
- **Components:** `security/guard/AccessGuard.java`, `exception/AppException.java`, `exception/ErrorCode.java`, `controller/GlobalExceptionHandler.java`, `service/provider/*Provider.java`, `models/Membership.java`, `models/constant/{MembershipStatus,TeamType,TeamRole}.java`, `service/membership/*Service.java`

---

## Context

Prior to this refactor, validation, authorization, and data retrieval were tightly coupled across PeacockXTR:
1. `*Provider` classes mixed read-through caching with business checks (`has*()`), write/delete operations (`MembershipProvider.deleteBulkMembership`), and duplicated `try/catch` wrapping into `DatabaseException`.
2. Authorization rules were split unevenly across `MessagePolicy`, `CommentPolicy`, `TeamPermission`, and inline service guards — some endpoints trusted client-supplied `X-Membership-Id` or `X-User-Role`, and `GET /channels/{id}/messages` did not check `X-User-Id`.
3. Nearly all business failures threw `BusinessLogicException` mapped to HTTP `400 BUSINESS_RULE_VIOLATION`, making it impossible for BFF/Frontend clients to distinguish validation errors (`400`), missing authentication (`401`), forbidden/pending access (`403`), missing entities (`404`), and state conflicts (`409`).
4. Adding a `PENDING` approval flow and soft-delete (`DELETED`) status to `membership` would have required editing dozens of scattered checks across REST services, storage controllers, and WebSocket security.

---

## Decision

### 1. Pure Data Providers (`service/provider/*`)
- All 9 `*Provider` classes (`UserProvider`, `TeamProvider`, `MembershipProvider`, `ChannelProvider`, `PostProvider`, `MessageProvider`, `CommentProvider`, `DirectMessageProvider`, `PrivateSessionProvider`) are strictly **read-only data access helpers**:
  - Expose `Optional<Cache*> findById(Long id)` (plus `MembershipProvider.findByUserAndTeam(userId, teamId)` backed by Redis key `USER_TEAM_MBS`) and static `toCache*(Entity)` mappers.
  - Zero `has*()` methods, zero write/delete methods, zero `try/catch` wrapping into custom DB exceptions, and zero duplicate error logging.
  - `UserProvider.toCacheUser` never caches password hashes in Redis.

### 2. Single Centralized Choke Point (`security/guard/AccessGuard`)
- Replaced `MessagePolicy`, `CommentPolicy`, and `TeamPermission` with one reusable component `AccessGuard` using the **Guard-that-Returns** pattern:
  - `requireAuthenticatedUserId(userId)` / `requireActiveCaller(userId)` (`401` missing/unknown, `403` blocked)
  - `requireActiveTargetUser(targetUserId)` (`400` invalid ID, `404` unknown, `403` blocked)
  - `requireActiveTeam(teamId)` (`404` missing or `DELETED`)
  - `requireTeamAccess(userId, teamId)` / `requireTeamMember` / `requireTeamWriter` / `requireTeamAdmin` (`403` for non-members, `PENDING`, `DELETED`, `READER` writes, or non-`OWNER`/`ADMIN`)
  - `requireChannelAccess(userId, channelId, expectedTeamId, requireWrite)`
  - `requirePostAccess(userId, postId, expectedTeamId, requireWrite)`
  - `requireSessionParticipant(userId, sessionId)`
- Every REST service, `PrivateStorageController`, `PublicStorageController`, and `WebSocketSecurityService` routes access checks through `AccessGuard`.
- Domain-specific invariants (e.g., author-only message editing, reply target scoping, last-owner leave guard) stay directly inside the target use-case service to preserve **Locality of Behavior (LoB)**.

### 3. Semantic Exception & Error Response Contract
- Replaced `BusinessLogicException` and `DatabaseException` with `AppException` + `ErrorCode`:
  - `VALIDATION_ERROR` (`400`), `UNAUTHORIZED` (`401`), `FORBIDDEN` (`403`), `NOT_FOUND` (`404`), `CONFLICT` (`409`), `PAYLOAD_TOO_LARGE` (`413`), `INTERNAL_ERROR` (`500`).
- `ErrorResponse` carries `{ error, message, traceId }` populated from SLF4J MDC (`MDCLogFilter`).
- Input-shape checks use Jakarta Bean Validation (`@Valid`) on request DTOs; `GlobalExceptionHandler` maps validation and binding errors to `400 VALIDATION_ERROR`, `DataIntegrityViolationException` to `409 CONFLICT`, and `DataAccessException` to `500 INTERNAL_ERROR`.

### 4. 3-State Membership Lifecycle (`ACTIVE`, `PENDING`, `DELETED`) & `TeamType` (`PUBLIC`, `PRIVATE`)
- Added `status` (`ACTIVE` | `PENDING` | `DELETED`, default `ACTIVE`), `updated_at`, and composite index `idx_membership_team_status (team_id, status)` to `membership`.
- Standardized `team.type` to `TeamType` (`PUBLIC` | `PRIVATE`).
- **Self-Service Join (`POST /api/v1/teams/{teamId}/memberships/join`):** `PUBLIC` team -> immediately `ACTIVE` (`MEMBER`); `PRIVATE` team -> `PENDING` (`MEMBER`).
- **Strict `PENDING` Enforcement:** `AccessGuard.requireTeamAccess` immediately rejects `PENDING` (and `DELETED`) memberships with `403 Forbidden` across all team resources (single `GET /teams/{teamId}`, channels, messages, posts, comments, events, emojis, memberships, storage, and WebSocket). Bulk `GET /api/v1/teams?teamIds=...` silently filters out `PENDING` teams.
- **Approval (`GET /pending`, `PUT /{membershipId}/approve`):** Strictly restricted via `AccessGuard.requireTeamAdmin` to `ACTIVE` `ADMIN` or `OWNER` of that exact team (`PENDING -> ACTIVE`).
- **Soft Delete & Unique-Key Reactivation:** Deleting a membership or deleting a team marks rows `status = 'DELETED'` instead of hard-deleting. When a previously `DELETED` user re-joins or is re-added by an admin, the existing row under `UNIQUE(user_id, team_id)` is reactivated in-place (`DELETED -> ACTIVE` or `PENDING`) with the same `membershipId`.

---

## Invariants

- Never reintroduce `has*()` or write methods into `*Provider` classes.
- Never bypass `AccessGuard` with client-supplied `X-Membership-Id` or `X-User-Role`.
- Active roster & user membership Redis sets (`MBS_IN_TEAMS`, `USER_MBS`) must contain **only** `ACTIVE` membership IDs; `PENDING` and `DELETED` records must never be added to those sets.

## Consequences

- **Pros:** Adding or modifying membership lifecycle rules now touches a single choke point (`AccessGuard`); clean semantic HTTP status codes for BFF/Frontend; zero over-fragmented policy classes; full IDOR & RBAC protection across REST, Storage, and WebSocket.
- **Cons:** Existing MySQL volumes require a one-time `ALTER TABLE membership` migration adding `status` and `updated_at`.
