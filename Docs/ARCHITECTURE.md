# PeacockXTR System Architecture

## 1. Runtime & Technology Stack

- **Language & Framework:** Java 21, Spring Boot `3.5.6`, Gradle (`build.gradle`)
- **Primary Database:** MySQL 8 (Spring Data JPA / Hibernate)
- **Cache & Coordination:** Redis (Spring Data Redis + Commons Pool2 + Jackson Blackbird)
- **Realtime Backplane:** RabbitMQ (Spring AMQP — Direct Exchange `the.direct.exchange`) + hardened read-only STOMP over WebSocket (`WebSocketConfig`, `WsTicketHandshakeInterceptor`, `WebSocketBindingInterceptor`, `SimpMessagingTemplate`) -> [Docs/websocket](./websocket/README.md)
- **Authentication & Hashing:** JJWT `0.11.5` (HS256), Argon2id (`Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8()` via BouncyCastle)
- **Serialization:** Global `JacksonConfig` registers `BlackbirdModule` and `JavaTimeModule`, disables `WRITE_DATES_AS_TIMESTAMPS` (ISO-8601 output), and ignores unknown properties
- **Scheduling & Observability:** `@EnableScheduling` (`PeacockXtApplication`), Spring Actuator + Micrometer Prometheus, OpenAPI (`springdoc-openapi-starter-webmvc-ui:2.8.16`), SLF4J MDC (`MDCLogFilter`)

---

## 2. Modular Monolith Topology

PeacockXTR is structured as a **layered modular monolith** under `src/main/java/com/github/peacockxt/`. Every domain follows a symmetrical vertical slice while sharing strict horizontal boundaries:

```mermaid
flowchart TD
    GW["API Gateway / BFF (APISIX)"] -->|"X-User-Id, X-Team-Id (optional), X-Idempotency-Key, X-Trace-Id"| FILTERS["HTTP Filters & Interceptors (MDCLogFilter -> IdempotencyInterceptor)"]
    FILTERS --> CTRL["controller/* (Thin HTTP Boundary + @Valid Bean Validation)"]
    CTRL --> SVC["service/<domain>/* (Create / Read / Update / Delete Use-Case Services)"]
    SVC --> GUARD_AUTH["security/guard/AccessGuard (Centralized Auth, RBAC & Lifecycle Guard)"]
    GUARD_AUTH --> PROV["service/provider/* (Pure Read-Through Cached Data Providers)"]
    SVC --> PROV
    SVC --> REPO["repository/implementation/* (MySQL via Spring Data JPA)"]
    SVC --> CDAO["infrastructure/cache/*RedisDao (Cache* POJO + ZSET/SET/HASH)"]
    SVC --> DISP["infrastructure/messagequeue/LocalEventDispatcher"]
    PROV --> REPO
    PROV --> CDAO
    CDAO --> GUARD["RedisOperationGuard (Circuit Breaker) + RedisBatch"]
    GUARD -.->|"Invalidate failures only"| RETRY["RedisRetryManager (Bounded Queue, 5s Scheduler)"]
    DISP -->|"afterCommit()"| RMQ["RabbitMQ Direct Exchange: the.direct.exchange"]
    RMQ --> NODEQ["Per-Node AnonymousQueue (DynamicBindingInstaller)"]
    NODEQ --> LISTENER["DirectMessageListener -> SimpMessagingTemplate (Server-Pub WS)"]
```

### Package Responsibilities & Dependency Rules

| Package | Responsibility | Strict Rules |
| :--- | :--- | :--- |
| `controller/` | HTTP routing, header/param binding, `@Valid` DTO validation, HTTP status mapping, `@Idempotent` annotation | **No business logic, no direct Repository or Redis DAO access** (except Storage controllers issuing upload tickets). |
| `filter/rest/` | `MDCLogFilter` (`@Order(1)`) and `IdempotencyInterceptor` (`/api/**`) | Applied transparently across REST endpoints. |
| `security/guard/` | `AccessGuard` — single centralized authorization, RBAC, and entity/membership lifecycle choke point (Guard-that-Returns pattern) | Shared by all REST services, Storage controllers, and `WebSocketSecurityService`. Resolves authoritative membership from `(X-User-Id, teamId)` and strictly rejects `PENDING`/`DELETED` memberships (`403`). |
| `exception/` | `AppException` and `ErrorCode` (`VALIDATION_ERROR`, `UNAUTHORIZED`, `FORBIDDEN`, `NOT_FOUND`, `CONFLICT`, `PAYLOAD_TOO_LARGE`, `INTERNAL_ERROR`) | Single application exception hierarchy mapped centrally by `GlobalExceptionHandler`. |
| `service/<domain>/` | Single-responsibility use-case classes (`Create*`, `Read*`, `Update*`/`Edit*`, `Delete*`) | Owns `@Transactional` boundaries, domain invariants (Locality of Behavior), MySQL writes, `afterCommit()` cache updates/invalidations, and `LocalEventDispatcher` calls. |
| `service/provider/` | Pure read-through cached data providers (`UserProvider`, `TeamProvider`, `MembershipProvider`, `ChannelProvider`, `PostProvider`, `MessageProvider`, `CommentProvider`, `DirectMessageProvider`, `PrivateSessionProvider`) | **Strictly read-only:** returns `Optional<Cache*>` via `findById(...)` (and `findByUserAndTeam` on `MembershipProvider`) plus static `toCache*` mappers. **Zero** business validation, `has*()` helpers, writes/deletes, or `DatabaseException` catch/log wrappers. |
| `models/constant/` | Domain constants & enums (`EntityStatus`, `MembershipStatus`, `TeamRole`, `TeamType`, `UserStatus`) | Canonical status/role/type parsing and helper predicates. |
| `repository/implementation/` | Spring Data JPA repositories operating on `models/*` | Handles all MySQL persistence and cursor-based index queries (`id < :cursorId ORDER BY id DESC`). |
| `models/` | JPA `@Entity` classes mapped to MySQL tables | **Never serialized directly into Redis.** |
| `infrastructure/cache/models/` | 11 flat 1:1 `Cache*` POJOs mirroring DB columns (`CacheUser` omits password hashes) | **Sole data contract** stored in typed `RedisTemplate<String, Cache*>` beans. |
| `infrastructure/cache/` | 10 `*RedisDao` classes + `RedisBatch` + `RedisOperationGuard` | Zero imports from `com.github.peacockxt.models`. All ZSET indexes use `StringRedisTemplate` + 19-digit zero-padded IDs + `score = 0.0`. |
| `infrastructure/constants/` | `RedisKey` (canonical key patterns, data types, base TTLs), `RealtimeEvent`, and `WebsocketDestination` | Single source of truth for Redis keyspace and RabbitMQ/STOMP routing patterns. |
| `infrastructure/messagequeue/` | `LocalEventDispatcher`, `DirectMessageListener`, `DynamicBindingInstaller` | Bridges transactional writes to RabbitMQ and fans out to WebSocket nodes. |

> **Storage Integration:** Object storage (`configuration/MinioConfig`, `infrastructure/storage/*`, `dto/response/UploadPolicyResponse`, `controller/PublicStorageController`, `controller/PrivateStorageController`, `controller/MinioWebhookController`, `service/storage/MinioWebhookService`) operates via standard S3 `PostPolicy` uploads (`{ uploadUrl, fields }`) and idempotent authenticated webhooks as specified in [ADR-007](./adr/ADR-007-zero-trust-minio-upload-and-apisix-storage-proxy.md) and [modules/Storage](./modules/Storage/README.md).

---

## 3. Global Error Handling Contract

Managed centrally by `controller/GlobalExceptionHandler.java` (`@RestControllerAdvice`). Every JSON error returns `ErrorResponse` (`{ "error": "<ErrorCode>", "message": "<reason>", "traceId": "<MDC traceId>" }`, omitting `traceId` when null):

| Exception / ErrorCode | HTTP Status | Error Code | Typical Source |
| :--- | :--- | :--- | :--- |
| `AppException.badRequest` / `@Valid` (`MethodArgumentNotValidException`, `ConstraintViolationException`, binding/missing param/header) | `400 Bad Request` | `VALIDATION_ERROR` | Blank fields, invalid `TeamType`/`TeamRole`, inverted event time, batch limit `> 100`, path traversal, blocked MIME |
| `AppException.unauthorized` | `401 Unauthorized` | `UNAUTHORIZED` | Missing/invalid/non-existent caller `X-User-Id`, invalid login credentials |
| `AppException.forbidden` | `403 Forbidden` | `FORBIDDEN` | Non-member, `PENDING` or `DELETED` membership, `READER` write attempt, non-creator/non-admin edit/delete, non-participant DM, modifying/removing `OWNER`, blocked user account, invalid refresh token |
| `AppException.notFound` | `404 Not Found` | `NOT_FOUND` | Missing entity, soft-deleted parent team/channel/post/session, cross-team/cross-channel/cross-post/cross-session target or reply target |
| `AppException.conflict` / `DataIntegrityViolationException` | `409 Conflict` | `CONFLICT` | Double delete, editing/replying to `DELETED` entity, duplicate membership/pending/emoji/session, approving non-`PENDING`, last `OWNER` leaving, unique constraint conflict |
| `AppException.payloadTooLarge` | `413 Payload Too Large` | `PAYLOAD_TOO_LARGE` | Private storage `batch-download-urls` exceeding 100 unique objects |
| `DataAccessException` / Fallback `Exception` | `500 Internal Server Error` | `INTERNAL_ERROR` | MySQL / JPA or unexpected runtime failures (logged once at `ERROR` level with stack trace) |
| Idempotency conflicts | `400` / `409` / cached status | Plain response body | `IdempotencyInterceptor` (`X-Idempotency-Key` / `X-User-Id` enforcement) |

---

## 4. Global Engineering Invariants (Do Not Break)

1. **No JPA Entities in Redis:** Every `*RedisDao` must accept and return `Cache*` POJOs from `infrastructure/cache/models/`. Never re-enable `Hibernate6Module` on `RedisConfig`. Never cache password hashes in `CacheUser`.
2. **No `double` Scores for Snowflake IDs:** All 7 ZSET index DAOs must store `String.format("%019d", id)` with `score = 0.0` in `StringRedisTemplate` and paginate via `ZREVRANGE` / `ZREVRANGEBYLEX`.
3. **Always Guard Cache Side Effects After DB Commit:** Both Redis mutations and RabbitMQ event publications inside `@Transactional` methods must execute inside `TransactionSynchronization.afterCommit()`.
4. **Never Queue Cache Writes to `RedisRetryManager`:** Only cache **invalidations** (`safeInvalidate`) are retried asynchronously via `RedisRetryManager` to prevent stale write resurrection.
5. **Every Redis Key Has a Jittered TTL:** All cached values/indexes apply base TTL from `RedisKey` plus random jitter (`0..1799s`) to prevent cache stampedes and unbounded memory leaks.
6. **Server-Pub Only for Realtime Events:** Clients never publish directly to STOMP topics to mutate state. All state mutations enter via REST -> MySQL commit -> `LocalEventDispatcher` -> RabbitMQ -> WebSocket fan-out.
7. **Single Authorization Choke Point (`AccessGuard`) & Pure Data Providers:** All team, channel, post, private-session, and caller checks must route through `AccessGuard` (never trust client-supplied `X-Membership-Id` or `X-User-Role`). Keep `*Provider` classes pure read-through caches returning `Optional<Cache*>`.
