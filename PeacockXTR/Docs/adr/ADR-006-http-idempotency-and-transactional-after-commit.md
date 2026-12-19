# ADR-006: HTTP Idempotency & After-Commit Side-Effect Discipline

- **Status:** Accepted
- **Date:** 2026-11-28
- **Components:** `annotation/Idempotent.java`, `configuration/WebMvcConfig.java`, `filter/rest/IdempotencyInterceptor.java`, `service/*/*Service.java`

---

## Context

Mobile and web clients retry timed-out POST/PUT/DELETE requests (creating channels, sending messages, creating posts/teams/events). Without server-side idempotency, retries produce duplicate Snowflake-keyed records and duplicate WebSocket broadcasts. Additionally, mutating Redis or publishing RabbitMQ events *before* MySQL commits leads to phantom cache entries and phantom realtime notifications whenever a transaction rolls back.

## Decision

### 1. Declarative REST Idempotency (`@Idempotent` + `IdempotencyInterceptor`)
- Registered on `/api/**` in `WebMvcConfig`.
- Activates **only** on controller handler methods annotated with `@Idempotent` (read endpoints are unaffected).
- **Required Headers:** `X-Idempotency-Key` and `X-User-Id` (returns HTTP `400 Bad Request` if either is missing/blank).
- **Redis Key Pattern:** `IK::{userId}::{method}::{requestURI}::{idempotencyKey}` stored in `StringRedisTemplate` with TTL `24 hours` (includes HTTP method so `POST`, `PUT`, and `DELETE` sharing the same URI and key never collide).
- **State Machine:**
  1. `preHandle`: Atomically executes `SETNX` (`setIfAbsent`) with value `"STARTED"` and 24h TTL.
  2. If key already exists:
     - Value is `"STARTED"` -> returns HTTP `409 Conflict` (`"Request is already in progress"`).
     - Value is a numeric HTTP status code (e.g. `"201"`, `"200"`, `"204"`) -> short-circuits and replays that exact HTTP status code without re-executing the controller.
  3. `afterCompletion`:
     - If `ex != null` or `response.getStatus() >= 400` -> **deletes** the key from Redis so the client may safely retry after transient errors.
     - Otherwise -> overwrites key with `String.valueOf(response.getStatus())` and 24h TTL.

### 2. After-Commit Side-Effect Discipline
Every transactional write service follows the same execution order:
1. Validate input shape via `@Valid` Bean Validation at the controller boundary, then enforce authorization & lifecycle preconditions via `AccessGuard` and local service invariants.
2. Persist changes to MySQL (`*Repository.save(...)`).
3. Call `localEventDispatcher.dispatchToRabbitMQ(...)` (which internally registers an `afterCommit()` hook when a transaction is active).
4. Register `TransactionSynchronizationManager.registerSynchronization(afterCommit -> ...)` to update or invalidate Redis via `*RedisDao`.

## Invariants

- Most `@Idempotent` endpoints return status-only payloads; endpoints returning a JSON body (such as `POST /memberships`, `POST /memberships/join`, `PUT /memberships/{id}/approve`) only replay the cached HTTP status code on duplicate idempotent replays (not the original body).
- Never mutate Redis or publish RabbitMQ messages eagerly inside a `@Transactional` method before commit.
- Cache updates on `Update*` services prefer **invalidation (`DEL`)** over overwriting, avoiding race conditions between concurrent updates (`UpdateTeamService` is the exception that writes `saveTeamInfo` after commit).

## Consequences

- **Pros:** Safe client retries on network timeouts, zero duplicate message/post/channel creation, no phantom events or poisoned caches on DB rollback.
- **Cons:** `IdempotencyInterceptor` calls `StringRedisTemplate` directly (not via `RedisOperationGuard`); if Redis is unavailable, `@Idempotent` write endpoints will fail fast rather than silently bypassing deduplication.
