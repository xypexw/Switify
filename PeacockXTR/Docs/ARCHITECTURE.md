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
    GW["API Gateway / BFF (APISIX)"] -->|"X-User-Id, X-Membership-Id, X-Team-Id, X-Idempotency-Key, X-Trace-Id"| FILTERS["HTTP Filters & Interceptors (MDCLogFilter -> IdempotencyInterceptor)"]
    FILTERS --> CTRL["controller/* (Thin HTTP Boundary)"]
    CTRL --> SVC["service/<domain>/* (Create / Read / Update / Delete Use-Case Services)"]
    SVC --> POL["policy/* & service/provider/TeamPermission (Authorization & Domain Rules)"]
    SVC --> PROV["service/provider/* (Cross-Domain Cached Lookup Providers)"]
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
| `controller/` | HTTP routing, header/param binding, HTTP status mapping, `@Idempotent` annotation | **No business logic, no direct Repository or Redis DAO access.** |
| `filter/rest/` | `MDCLogFilter` (`@Order(1)`) and `IdempotencyInterceptor` (`/api/**`) | Applied transparently across REST endpoints. |
| `service/<domain>/` | Single-responsibility use-case classes (`Create*`, `Read*`, `Update*`/`Edit*`, `Delete*`) | Owns `@Transactional` boundaries, MySQL writes, `afterCommit()` cache updates/invalidations, and `LocalEventDispatcher` calls. |
| `service/provider/` | Read-through cached single-entity lookup helpers (`UserProvider`, `TeamProvider`, `MembershipProvider`, `ChannelProvider`, `PostProvider`, `PrivateSessionProvider`, `TeamPermission`, etc.) | Returns flat `Cache*` POJOs (never raw JPA entities with open lazy proxies). |
| `policy/` | Reusable validation & authorization rules (`MessagePolicy`, `CommentPolicy`) *(Team, Channel, Post, Event, and DM services use self-contained service guards)* | Throws `BusinessLogicException` (mapped to HTTP 400 by `GlobalExceptionHandler`). |
| `repository/implementation/` | Spring Data JPA repositories operating on `models/*` | Handles all MySQL persistence and cursor-based index queries (`id < :cursorId ORDER BY id DESC`). |
| `models/` | JPA `@Entity` classes mapped to MySQL tables | **Never serialized directly into Redis.** |
| `infrastructure/cache/models/` | 11 flat 1:1 `Cache*` POJOs mirroring DB columns | **Sole data contract** stored in typed `RedisTemplate<String, Cache*>` beans. |
| `infrastructure/cache/` | 10 `*RedisDao` classes + `RedisBatch` + `RedisOperationGuard` | Zero imports from `com.github.peacockxt.models`. All ZSET indexes use `StringRedisTemplate` + 19-digit zero-padded IDs + `score = 0.0`. |
| `infrastructure/constants/` | `RedisKey` (canonical key patterns, data types, base TTLs) and `WebsocketDestination` | Single source of truth for Redis keyspace and RabbitMQ/STOMP routing patterns. |
| `infrastructure/messagequeue/` | `LocalEventDispatcher`, `DirectMessageListener`, `DynamicBindingInstaller` | Bridges transactional writes to RabbitMQ and fans out to WebSocket nodes. |

> **Storage Integration:** Object storage (`configuration/MinioConfig`, `infrastructure/storage/*`, `dto/response/UploadPolicyResponse`, `controller/PublicStorageController`, `controller/PrivateStorageController`, `controller/MinioWebhookController`, `service/storage/MinioWebhookService`) operates via standard S3 `PostPolicy` uploads (`{ uploadUrl, fields }`) and idempotent authenticated webhooks as specified in [ADR-007](./adr/ADR-007-zero-trust-minio-upload-and-apisix-storage-proxy.md) and [modules/Storage](./modules/Storage/README.md).

---

## 3. Global Error Handling Contract

Managed centrally by `controller/GlobalExceptionHandler.java` (`@RestControllerAdvice`):

| Exception | HTTP Status | Error Code | Typical Source |
| :--- | :--- | :--- | :--- |
| `BusinessLogicException` | `400 Bad Request` | `BUSINESS_RULE_VIOLATION` | Policy/service validation failures (not found, unauthorized role, team mismatch, deleted parent) |
| `DataAccessException` | `500 Internal Server Error` | `INTERNAL_SERVER_ERROR` | MySQL / JPA infrastructure failures |
| `ResponseStatusException` | Status from exception (`401`, `403`, etc.) | Spring default | `UserLoginService` authentication & refresh token validation |
| Idempotency conflicts | `400` / `409` / cached status | Plain response body | `IdempotencyInterceptor` (`X-Idempotency-Key` / `X-User-Id` enforcement) |

---

## 4. Global Engineering Invariants (Do Not Break)

1. **No JPA Entities in Redis:** Every `*RedisDao` must accept and return `Cache*` POJOs from `infrastructure/cache/models/`. Never re-enable `Hibernate6Module` on `RedisConfig`.
2. **No `double` Scores for Snowflake IDs:** All 7 ZSET index DAOs must store `String.format("%019d", id)` with `score = 0.0` in `StringRedisTemplate` and paginate via `ZREVRANGE` / `ZREVRANGEBYLEX`.
3. **Always Guard Cache Side Effects After DB Commit:** Both Redis mutations and RabbitMQ event publications inside `@Transactional` methods must execute inside `TransactionSynchronization.afterCommit()`.
4. **Never Queue Cache Writes to `RedisRetryManager`:** Only cache **invalidations** (`safeInvalidate`) are retried asynchronously via `RedisRetryManager` to prevent stale write resurrection.
5. **Every Redis Key Has a Jittered TTL:** All cached values/indexes apply base TTL from `RedisKey` plus random jitter (`0..1799s`) to prevent cache stampedes and unbounded memory leaks.
6. **Server-Pub Only for Realtime Events:** Clients never publish directly to STOMP topics to mutate state. All state mutations enter via REST -> MySQL commit -> `LocalEventDispatcher` -> RabbitMQ -> WebSocket fan-out.
