# System Architecture & Engineering Plan — The-App

> **Scope:** Cross-repository architecture specification, edge security matrix, end-to-end runtime data flows, persistence & cache engineering invariants, resource governance, and scaling plan across `Sparkle`, `Xcelerator`, `PeacockXTR`, and `Midnight`.

---

## 1. Architectural Vision & Design Principles

**The-App** is engineered around five explicit architectural choices designed for high throughput, predictable latency under failure, and clean operational boundaries:

1. **Modular Monolith Core (`PeacockXTR`) + Polyglot Go BFF (`Xcelerator`):**  
   Core transactional domains live inside a strict layered modular monolith in Java 21 (with virtual threads enabled via `spring.threads.virtual.enabled=true`, `open-in-view=false`, and HikariCP pooling), eliminating distributed transaction overhead across teams, channels, messages, posts, comments, DMs, and events. Meanwhile, fan-out read aggregation, concurrent profile/URL hydration, and RBAC pre-checks sit in a lightweight stateless Go 1.23 / Fiber v2 BFF (`Xcelerator`) optimized for goroutine concurrency (`errgroup`, `singleflight`).
2. **Zero-Trust Edge Gateway (`Apache APISIX`):**  
   External clients never communicate directly with `Xcelerator`, `PeacockXTR`, `MySQL`, `Redis`, `RabbitMQ`, or internal `Silo/MinIO` ports. APISIX strips spoofable internal headers, validates Bearer JWT sessions directly against Redis in Lua, injects signed perimeter headers (`X-User-Id`, `Custom-User-Id`, `X-Gateway-Secret`), and enforces distributed rate limits.
3. **Read-Only Server-Pub Realtime Backplane:**  
   Clients never publish business mutations over WebSockets. Every write enters via REST -> MySQL `@Transactional` commit -> `TransactionSynchronization.afterCommit()` -> RabbitMQ `the.direct.exchange` -> per-node ephemeral `AnonymousQueue` -> `SimpMessagingTemplate` STOMP push.
4. **Zero-Trust Direct-to-Object Storage:**  
   Large binary uploads bypass both Spring Boot and the BFF via server-signed S3 `PostPolicy` forms (`{ uploadUrl, fields }`) paired with single-use Redis `UPLOAD_TICKET`s and idempotent authenticated MinIO webhooks.
5. **Failure Isolation & Graceful Degradation:**  
   Redis read failures or open circuit breakers degrade transparently to MySQL keyset queries; BFF secondary hydrations (avatars, attachments) degrade gracefully without failing primary feeds; bounded virtual-thread retry queues only retry cache *invalidations* to prevent stale-write resurrection.

---

## 2. Full System & Network Topology

Deployment splits runtime infrastructure and telemetry across two isolated Docker bridge networks (`peacock_network` in `Sparkle` and `monitoring_network` in `Midnight`):

```mermaid
flowchart TB
    CLIENT["Web / Mobile Clients"] -->|"HTTPS / WSS"| CF["Cloudflare Tunnel (cloudflared)"]
    CF --> APISIX["Apache APISIX 3.9 (:9080)"]

    subgraph PEACOCK_NET["peacock_network (Sparkle Deployment)"]
        APISIX -->|"POST /api/auth/login & /refresh"| XTR["PeacockXTR Core (Java 21 :8080)"]
        APISIX -->|"GET /ws & /ws-sockjs (chash sticky)"| XTR
        APISIX -->|"/bff/* (+ X-User-Id, X-Gateway-Secret)"| BFF["Xcelerator BFF (Go 1.23 :8081)"]
        APISIX -->|"/peacock-bucket-public/* & /private/*"| SILO["Silo / MinIO S3 (:9000)"]

        BFF -->|"Parallel Read Hydration & Write Forwarding"| XTR
        SILO -->|"Authenticated Webhook (/api/minio/webhook)"| XTR

        XTR -->|"JPA + Keyset Cursor Scans"| MYSQL[("MySQL 8.4 (peacockDb :3306)")]
        XTR -->|"Cache* POJOs, ZSET, Idempotency, Tickets"| REDIS[("Redis (:6379)")]
        APISIX -.->|"Session Verify & Rate Limit"| REDIS
        XTR -->|"afterCommit() DirectExchange"| RMQ["RabbitMQ 3.13 (the.direct.exchange :5672)"]
        RMQ -->|"Ref-Counted AnonymousQueue"| XTR

        REXP["redis-exporter (:9121)"] --> REDIS
        FB["Filebeat 8.10.4"] -.->|"Tail /var/log/peacock/*.log"| XTR
    end

    subgraph MON_NET["monitoring_network (Midnight Observability)"]
        PROM["Prometheus (:9090)"] --> GRAF["Grafana (:3000)"]
        ES["Elasticsearch 8.10.4 (:9200)"] --> KIB["Kibana 8.10.4 (:5601)"]
    end

    PROM -.->|"Scrape /actuator/prometheus (:8080)"| XTR
    PROM -.->|"Scrape (:9121)"| REXP
    FB -->|"Ship Logs (:9200)"| ES
```

---

## 3. Edge Security & APISIX Routing Matrix

Configured declaratively in [`Sparkle/deployment/apisix/apisix.yaml`](./Sparkle/deployment/apisix/apisix.yaml) (`nginx_config.http.client_max_body_size: 55m` in [`config.yaml`](./Sparkle/deployment/apisix/config.yaml)):

| Priority | Route ID | URI / Methods | Upstream Target | Security, Auth & Rate-Limit Controls |
| :---: | :--- | :--- | :--- | :--- |
| **100** | `deny-internal-route` | `/api/minio/*`, `/actuator/*`, `/swagger-ui/*`, `/v3/api-docs/*`, `/test-json` | `spring-boot-upstream` *(blocked)* | Lua `rewrite` phase returns `403 {"error":"Forbidden"}` immediately. |
| **10** | `public-auth-route` | `/api/auth/login`, `/api/auth/refresh` (`POST`, `OPTIONS`) | `peacock-app:8080` (`roundrobin`) | CORS + strips all internal headers (`X-User-Id`, `Custom-User-Id`, `X-Membership-Id`, `X-User-Role`, `X-Team-Id`, `X-Gateway-Secret`) + Redis IP rate limit (`20 req / 60s`). |
| **8** | `websocket-route` | `/ws`, `/ws/*`, `/ws-sockjs`, `/ws-sockjs/*` | `peacock-app:8080` (`chash` on `remote_addr`) | `enable_websocket: true`, sticky routing; handshake security enforced via single-use `WS_TICKET`. |
| **6** | `minio-public-bucket-route` | `/peacock-bucket-public`, `/peacock-bucket-public/*` (`GET`, `HEAD`, `POST`, `OPTIONS`) | `minio:9000` (`pass_host: rewrite`) | Blocks `PUT`/`DELETE`; `client-control` max body `6 MB` (`6291456` bytes); CORS (`expose_headers: ETag`); Redis IP rate limit (`180 req / 60s`). |
| **6** | `minio-private-bucket-route` | `/peacock-bucket-private`, `/peacock-bucket-private/*` (`GET`, `HEAD`, `POST`, `OPTIONS`) | `minio:9000` (`pass_host: rewrite`) | Blocks `PUT`/`DELETE`; `client-control` max body `55 MiB` (`57671680` bytes); CORS (`expose_headers: ETag`); Redis IP rate limit (`180 req / 60s`). |
| **5** | `bff-protected-route` | `/bff/*` (`GET`, `POST`, `PUT`, `DELETE`, `HEAD`, `OPTIONS`) | `peacock-bff:8081` (`roundrobin`) | CORS + strips untrusted internal headers -> regex checks Bearer JWT -> looks up `peacockxt:session:token:<jwt>` in Redis -> strips `Authorization`, injects `X-User-Id`, `Custom-User-Id`, and `X-Gateway-Secret` -> per-user Redis rate limit (`300 req / 60s`). |

### Defense-in-Depth Trust Chain
1. **Perimeter (`APISIX`):** External callers cannot forge `X-User-Id`, `X-Membership-Id`, `X-User-Role`, `X-Team-Id`, or `X-Gateway-Secret` because APISIX unconditionally clears them in `rewrite`.
2. **BFF Boundary (`Xcelerator/middleware.go`):** `gatewayAuthMiddleware` verifies `X-Gateway-Secret` via constant-time `subtle.ConstantTimeCompare` and requires positive numeric `X-User-Id`, while `requireIdempotencyMiddleware` mandates a valid UUID `Idempotency` (or `X-Idempotency-Key`) header on every mutating route.
3. **Core Domain Boundary (`PeacockXTR`):** Even with trusted headers ([ADR-001](./PeacockXTR/Docs/adr/ADR-001-bff-trust-and-gateway-headers.md)), domain services and policies (`MessagePolicy`, `CommentPolicy`, `WebSocketSecurityService`) cross-check persisted team memberships, non-`DELETED` parent status, and cross-resource ownership to prevent IDOR.

---

## 4. Core Runtime Data Flows

### 4.1 Read Aggregation & Concurrent Hydration (`Xcelerator` -> `PeacockXTR`)

```mermaid
sequenceDiagram
    participant C as Client
    participant GW as APISIX (:9080)
    participant R as Redis
    participant BFF as Xcelerator BFF (:8081)
    participant XTR as PeacockXTR (:8080)

    C->>GW: GET /bff/teams/:teamId/channels/:channelId/messages (Bearer JWT)
    GW->>R: GET peacockxt:session:token:<jwt>
    R-->>GW: userId
    GW->>BFF: Forward + X-User-Id, X-Gateway-Secret, X-Trace-Id

    BFF->>BFF: Check TTL cache & singleflight for (userId, teamId)
    opt Cache miss
        BFF->>XTR: GET /api/v1/teams/:teamId/memberships/me
        XTR-->>BFF: UpstreamMembership (membershipId, role)
    end

    BFF->>XTR: GET /api/v1/channels/:channelId/messages?cursorId=... (+ X-Membership-Id)
    XTR-->>BFF: []UpstreamMessage

    par Parallel Hydration via errgroup (100-item chunks)
        BFF->>XTR: GET /api/v1/users?userIds=... (senderIds + replierIds)
        XTR-->>BFF: []UpstreamUser
    and
        BFF->>XTR: POST /api/v1/private-storage/batch-download-urls (prefix-filtered "channels/{channelId}/")
        XTR-->>BFF: map[objectKey]presignedUrl
    end

    BFF-->>C: 200 OK Paginated HydratedMessage[] + X-Trace-Id
```

*Note:* Secondary hydration calls (`FetchUsersMap` and `SignPrivateKeys` in [`Xcelerator/hydrate.go`](./Xcelerator/hydrate.go)) log warnings and degrade gracefully if partially unavailable so core message timelines remain readable. `SignPrivateKeys` strictly filters keys by `allowedPrefix` (`channels/{channelId}/`, `posts/{postId}/`, `sessions/{sessionId}/`) and rejects `..` or `\` path traversal before requesting presigned URLs.

### 4.2 Transactional Write, Idempotency & Realtime Fan-Out

```mermaid
sequenceDiagram
    participant C as Client
    participant BFF as Xcelerator BFF
    participant IDEM as IdempotencyInterceptor
    participant SVC as PeacockXTR Service (@Transactional)
    participant DB as MySQL 8.4
    participant R as Redis
    participant RMQ as RabbitMQ (the.direct.exchange)
    participant WS as DirectMessageListener + SimpleBroker

    C->>BFF: POST /bff/teams/:teamId/channels/:channelId/messages (Idempotency: UUID)
    BFF->>BFF: Validate UUID header + resolve X-Membership-Id
    BFF->>IDEM: POST /api/v1/channels/:channelId/messages (+ X-Idempotency-Key)

    IDEM->>R: SETNX IK::{userId}::{method}::{uri}::{key} = "STARTED" (24h TTL)
    alt Key already "STARTED"
        IDEM-->>C: 409 Conflict
    else Key holds cached status (e.g., "201")
        IDEM-->>C: Replay cached HTTP status
    end

    IDEM->>SVC: Execute use-case
    SVC->>SVC: Check policy / membership + generate Snowflake ID
    SVC->>DB: INSERT row (inside @Transactional)
    SVC->>SVC: Queue LocalEventDispatcher + Redis update/eviction in afterCommit()
    DB-->>SVC: COMMIT OK

    par TransactionSynchronization.afterCommit()
        SVC->>R: Atomic Lua ADD_IF_EXISTS_SCRIPT (ZSET) / cache update
    and
        SVC->>RMQ: convertAndSend("the.direct.exchange", "/topic/channel.{id}", InternalEvent)
    end

    IDEM->>R: Save HTTP status code (or DEL on status >= 400 / exception)
    IDEM-->>BFF: 201 Created
    BFF-->>C: 201 Created

    RMQ-->>WS: Deliver to bound per-node AnonymousQueue
    WS->>C: STOMP MESSAGE SocketEvent{eventType, timestamp, data}
```

### 4.3 Hardened WebSocket Connection Lifecycle

```mermaid
sequenceDiagram
    participant C as Client
    participant GW as APISIX
    participant BFF as Xcelerator
    participant XTR as PeacockXTR (HTTP / WS)
    participant R as Redis
    participant RMQ as RabbitMQ

    C->>GW: POST /bff/ws-ticket (Bearer JWT)
    GW->>BFF: Forward + X-User-Id
    BFF->>XTR: POST /api/v1/ws-ticket
    XTR->>XTR: Validate userId > 0 & UserProvider.hasUser(userId)
    XTR->>R: SET peacockxt:ws_ticket:{uuid} = "{userId}" (TTL 30s)
    XTR-->>C: { ticket, expiresInSeconds: 30 }

    C->>GW: GET /ws?ticket={uuid}&destination=CHANNEL&targetId={channelId} (Upgrade)
    GW->>XTR: Route 2 (chash sticky) -> WsTicketHandshakeInterceptor
    XTR->>XTR: Step 1: Fail-fast query validation before touching Redis
    XTR->>R: Step 2: Atomic GETDEL peacockxt:ws_ticket:{uuid}
    XTR->>XTR: Step 3: WebSocketSecurityService checks channel != DELETED & team membership
    XTR-->>C: 101 Switching Protocols (pinned WS_DESTINATION = /topic/channel.{id})

    C->>XTR: STOMP CONNECT -> SUBSCRIBE /topic/channel.{id}
    XTR->>XTR: Command whitelist + Lock-free CAS GCRA (1 frame/3s, burst 6) + Destination match
    opt First local subscriber on this node (ref-count 0 -> 1)
        XTR->>RMQ: amqpAdmin.declareBinding(nodeQueue -> the.direct.exchange, /topic/channel.{id})
    end
```

### 4.4 Zero-Trust Media Upload & Authenticated Webhook Commit

```mermaid
sequenceDiagram
    participant C as Client
    participant BFF as Xcelerator BFF
    participant XTR as PeacockXTR
    participant R as Redis
    participant SILO as Silo / MinIO (:9000 via APISIX)

    C->>BFF: POST /bff/storage/private/upload-policy { type: "MESSAGE_FILE", teamId, ... }
    BFF->>XTR: POST /api/v1/private-storage/upload-policy (+ X-Membership-Id)
    XTR->>XTR: Validate channel/post/session permission & sanitize filename
    XTR->>R: SET peacockxt:upload:ticket:{ticketId} (JSON metadata)
    XTR-->>C: UploadPolicyResponse { uploadUrl, fields (signed offline in us-east-1) }

    C->>SILO: Multipart POST { fields + file } (via APISIX Route 5 or 6)
    SILO-->>C: 204 No Content

    SILO->>XTR: POST /api/minio/webhook (Authorization: Bearer ${MINIO_WEBHOOK_SECRET})
    XTR->>XTR: Constant-time MessageDigest.isEqual check
    XTR->>R: Atomic GETDEL peacockxt:upload:ticket:{ticketId}
    alt Duplicate webhook delivery matching :committed marker
        XTR-->>SILO: 200 OK (Idempotent no-op)
    else Valid ticket matching bucket + objectKey + type
        XTR->>R: SET {ticketKey}:committed = "{bucket}/{objectKey}" (24h TTL)
        XTR->>XTR: Commit domain record (Avatar / Emoji / Message / DM / Comment)
        Note over XTR,SILO: On downstream throw or invalid ticket, compensation deleteObject() cleans Silo
    end
```

---

## 5. Data Persistence, Indexing & Caching Engineering

### 5.1 MySQL 8.4 Schema & Covering Keyset Indexes
Defined in [`Sparkle/deployment/seeds/mysql/Database.sql`](./Sparkle/deployment/seeds/mysql/Database.sql) across **11 tables**:
`user`, `team`, `membership`, `channel`, `message`, `private_session`, `direct_message`, `post`, `comment`, `event`, `custom_emoji`.

All timeline and list endpoints avoid `OFFSET N` degradation by using keyset pagination (`id < :cursorId ORDER BY id DESC`) backed by aligned composite B-Tree indexes ([ADR-002](./PeacockXTR/Docs/adr/ADR-002-snowflake-id-and-lex-zset-pagination.md)):
- `channel`: `idx_channel_team_id_status (team_id, channel_id, status)`
- `message`: `idx_channel_message (channel_id, message_id)`
- `direct_message`: `idx_session_message (session_id, message_id)`
- `post`: `idx_post_team_id_status (team_id, post_id, status)`
- `comment`: `idx_comment_post_id_status (post_id, comment_id, status)`
- `event`: `idx_event_team_id_status (team_id, event_id, status)`

### 5.2 64-Bit Snowflake ID Bit Layout & Lexicographical ZSETs
`SnowflakeIdGenerator` generates globally unique, time-sortable 64-bit IDs using a `ReentrantLock` (Java 21 virtual-thread safe) with epoch `2024-01-01T00:00:00Z` (`1704067200000L`):

| Bit Range | Width | Field | Notes |
| :---: | :---: | :--- | :--- |
| `63` | 1 bit | Sign bit (`0`) | Always non-negative `Long` |
| `62..22` | 41 bits | Timestamp delta (ms) | Since `2024-01-01T00:00:00Z`; throws on clock regression |
| `21..12` | 10 bits | Worker ID (`0..1023`) | Configured via `WORKER_ID` (`application.properties`) |
| `11..0` | 12 bits | Per-ms Sequence (`0..4095`) | Rolls cleanly to next millisecond when exhausted |

Because Redis ZSET scores are IEEE-754 `double` floats (exact integer precision only up to $2^{53}$), storing 64-bit Snowflake IDs as scores truncates lower bits. All 7 ZSET index DAOs therefore encode members as **19-digit zero-padded strings** (`String.format("%019d", id)`) with **`score = 0.0`**, sorting lexicographically via `ZREVRANGE` and `ZREVRANGEBYLEX` with bounded hot windows (`300` messages/DMs, `500` comments/posts/events/channels, `1000` private sessions).

### 5.3 Six Global Engineering Invariants (`PeacockXTR`)
1. **No JPA Entities in Redis:** All 10 `*RedisDao` classes store and return only the 11 flat `Cache*` POJOs in `infrastructure/cache/models/`. `Hibernate6Module` is disabled on `RedisConfig`.
2. **No `double` Scores for Snowflake IDs:** Every ZSET member uses `%019d` string formatting at `score = 0.0`. Historical fallback reads (`cursorId != null` missing Redis) never backfill into the hot-head ZSET.
3. **Always Guard Side Effects with `afterCommit()`:** Redis updates/invalidations and `LocalEventDispatcher` RabbitMQ publishes inside `@Transactional` methods run strictly inside `TransactionSynchronization.afterCommit()`.
4. **Never Queue Cache Writes to `RedisRetryManager`:** Only `safeInvalidate` failures are retried asynchronously via the bounded `LinkedBlockingQueue<>(5_000)` (`RedisOperationGuard` opens for `15s` after `5` consecutive Redis failures).
5. **Every Redis Key Carries a Jittered TTL:** Base TTLs from `RedisKey` add `0..1799s` random jitter to prevent expiration stampedes.
6. **Atomic Cold-Cache Guard (`ADD_IF_EXISTS_SCRIPT`):** Single-item ZSET insertions execute Lua `EXISTS` + `ZADD` + `ZREMRANGEBYRANK` + `EXPIRE` atomically so cold ZSETs are never poisoned into 1-item caches.

---

## 6. Observability & Resource Governance (`Midnight` & `Sparkle`)

Observability runs as a decoupled stack ([`Midnight/docker-compose.yml`](./Midnight/docker-compose.yml)) scraping targets defined in [`Midnight/prometheus.yml`](./Midnight/prometheus.yml):

| Component | Port | Collection / Pipeline Role | Explicit Resource & Retention Budget |
| :--- | :---: | :--- | :--- |
| **PeacockXTR** | `8080` | Exposes `/actuator/prometheus`; writes multiline logs to `/var/log/peacock` with `X-Trace-Id` MDC | `4G` memory limit, `2.5` CPUs, `UseG1GC`, `InitialRAMPercentage=50`, `MaxRAMPercentage=75` |
| **Filebeat** | — | Tails `/var/log/peacock/*.log` with multiline timestamp grouping -> ships to Elasticsearch | `logging.level: info` ([`filebeat.yml`](./Sparkle/deployment/filebeat.yml)) |
| **Redis Exporter** | `9121` | Exports Redis memory, hit ratio, keyspace, and command stats | Lightweight sidecar on `peacock_network` |
| **Prometheus** | `9090` | Scrapes `PeacockXT`, `PeacockBFF`, `redis-exporter`, and `windows-exporter` every `15s` | `450m` container cap, `GOMEMLIMIT=320MiB`, `7d` / `1GB` TSDB WAL-compressed retention |
| **Grafana** | `3000` | Pre-provisioned dashboards: `spring-boot.json`, `redis.json`, `windows.json` | `256m` container cap, `GOMEMLIMIT=180MiB`, telemetry disabled |
| **Elasticsearch** | `9200` | Single-node log indexing store (`es_data` volume) | `1150m` container cap, `-Xms512m -Xmx512m`, ML & GeoIP downloader disabled |
| **Kibana** | `5601` | Log search & trace ID correlation UI (`X-Trace-Id`) | `800m` container cap, `NODE_OPTIONS=--max-old-space-size=512`, Fleet/telemetry disabled |

---

## 7. Architecture Decision Records (ADR) Summary

| ADR | Problem Solved | Key Architectural Decision | Trade-Off Accepted |
| :--- | :--- | :--- | :--- |
| [ADR-001](./PeacockXTR/Docs/adr/ADR-001-bff-trust-and-gateway-headers.md) | Redundant JWT parsing across internal calls | Edge JWT/Redis session validation at APISIX + trusted headers + internal policy/ownership defense-in-depth | Internal Docker network isolation must strictly block direct access to `peacock-app:8080` |
| [ADR-002](./PeacockXTR/Docs/adr/ADR-002-snowflake-id-and-lex-zset-pagination.md) | Offset pagination drift, virtual-thread pinning, IEEE-754 `double` ZSET truncation | `ReentrantLock` 64-bit Snowflake + 19-digit `%019d` ZSET at `score = 0.0` + `ZREVRANGEBYLEX` + MySQL covering indexes | Cursor-only pagination (no arbitrary page jumps) |
| [ADR-003](./PeacockXTR/Docs/adr/ADR-003-cache-models-decoupling-and-redis-resilience.md) | Hibernate proxy serialization errors & Redis outage cascades | 11 flat `Cache*` POJOs + `RedisOperationGuard` 15s circuit breaker + bounded `RedisRetryManager` (`5,000` queue, invalidations only) | Explicit inline `Entity -> Cache*` mapping inside services |
| [ADR-004](./PeacockXTR/Docs/adr/ADR-004-cold-cache-poisoning-and-tombstone-semantics.md) | 1-item ZSET cold-cache poisoning & reply-chain breakage on delete | Atomic Lua `ADD_IF_EXISTS_SCRIPT` + visible chat tombstones (`Message`, `DirectMessage`) vs. hidden soft-deletes | Clients check `status === "DELETED"` before parsing JSON chat payloads |
| [ADR-005](./PeacockXTR/Docs/adr/ADR-005-server-pub-websocket-and-rabbitmq-backplane.md) | Multi-node WebSocket delivery & split-brain client writes | Read-only STOMP channel (`WS_TICKET` `GETDEL`, GCRA rate limit) + RabbitMQ `the.direct.exchange` -> ref-counted `AnonymousQueue`s | Best-effort `afterCommit()` publish (no transactional outbox table yet) |
| [ADR-006](./PeacockXTR/Docs/adr/ADR-006-http-idempotency-and-transactional-after-commit.md) | Duplicate retries & phantom events on DB rollback | `@Idempotent` `IdempotencyInterceptor` (`SETNX`, 24h status replay) + strict `afterCommit()` side-effect ordering | `@Idempotent` write paths fail fast if Redis is unavailable |
| [ADR-007](./PeacockXTR/Docs/adr/ADR-007-zero-trust-minio-upload-and-apisix-storage-proxy.md) | Arbitrary `objectKey` spoofing, proxy `SignatureDoesNotMatch`, unauthenticated webhooks | Server-signed offline `us-east-1` `PostPolicy` + Redis `UPLOAD_TICKET` + authenticated webhook (`:committed` idempotency + cleanup) + APISIX S3 proxy | Two-step upload flow (policy request -> S3 multipart -> async webhook commit) |

---

## 8. Architecture Evolution & Scaling Plan

The codebase is structured to evolve smoothly across three operational phases without rewriting domain logic:

### Phase 1 — Implemented Production-Ready Single-Node Stack *(Current)*
- Full Docker Compose orchestration (`Sparkle`) with isolated `Midnight` observability stack.
- Zero-trust APISIX perimeter, concurrent Go BFF hydration, Java 21 virtual-thread modular monolith, RabbitMQ per-node dynamic topic bindings, Silo S3 zero-trust upload pipeline, and strict container memory budgets.

### Phase 2 — Horizontal Scaling & High Availability *(Near-Term)*
- **Stateless Multi-Replica Compute:** Scale `peacock-app` and `peacock-bff` horizontally behind APISIX. `DynamicBindingInstaller` + per-node `AnonymousQueue` already partitions RabbitMQ fan-out dynamically across nodes; replace `cloudflared` container IP sticky hashing on Route 2 with `X-Forwarded-For` or direct client IP hashing for multi-node WebSocket balancing.
- **Data Tier HA:** Move from single-instance containers to **MySQL Primary + Read Replicas** (routing `Read*Service` keyset fallbacks to replicas), **Redis Sentinel / Cluster**, and **RabbitMQ Quorum Queues** for durable broker HA.
- **Telemetry & Secrets Parity:** Expose a native Prometheus `/metrics` endpoint directly on `Xcelerator` (matching `Midnight/prometheus.yml`'s `PeacockBFF` job), and externalize secrets (`REDIS_PASSWORD`, `MINIO_WEBHOOK_SECRET`, `BFF_GATEWAY_SECRET`, JWT `SECRET_KEY`) to Vault or SOPS.

### Phase 3 — Distributed Scale & Ecosystem Maturity *(Long-Term)*
- **Transactional Outbox / CDC:** Introduce a MySQL outbox table (or Debezium CDC) alongside `LocalEventDispatcher` to guarantee at-least-once RabbitMQ publication even if the broker experiences transient downtime right at `afterCommit()`.
- **Distributed Tracing:** Upgrade `X-Trace-Id` correlation into full OpenTelemetry spans spanning `APISIX -> Xcelerator -> PeacockXTR -> MySQL/Redis/RabbitMQ/Silo`.
- **Selective Service Extraction:** Because `PeacockXTR` enforces strict vertical package boundaries and zero direct cross-domain JPA coupling inside `infrastructure/cache/`, high-load domains (e.g., full-text search indexing, push notifications, or async media transcoding) can be extracted into standalone services consuming the existing RabbitMQ event contracts ([`asyncapi.yaml`](./PeacockXTR/Docs/asyncapi.yaml)).
- **Automated Quality Gates:** Expand Testcontainers suites (`spring-boot-testcontainers` for MySQL + RabbitMQ) and add `k6` load-testing gates validating ZSET pagination, GCRA WebSocket limits, and BFF hydration latencies in CI.
