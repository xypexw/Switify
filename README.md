# The-App — Peacock Real-Time Collaboration Platform

[![Java 21](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white)](./PeacockXTR)
[![Spring Boot 3.5.6](https://img.shields.io/badge/Spring%20Boot-3.5.6-6DB33F?logo=springboot&logoColor=white)](./PeacockXTR/build.gradle)
[![Go 1.23](https://img.shields.io/badge/Go-1.23-00ADD8?logo=go&logoColor=white)](./Xcelerator/go.mod)
[![Fiber v2](https://img.shields.io/badge/Fiber-v2.52-00ACD7?logo=go&logoColor=white)](./Xcelerator)
[![Apache APISIX 3.9](https://img.shields.io/badge/Apache%20APISIX-3.9.0-E8433E?logo=apache&logoColor=white)](./Sparkle/deployment/apisix/apisix.yaml)
[![MySQL 8.4](https://img.shields.io/badge/MySQL-8.4-4479A1?logo=mysql&logoColor=white)](./Sparkle/deployment/seeds/mysql/Database.sql)
[![Redis](https://img.shields.io/badge/Redis-Cache%20%26%20ZSET-DC382D?logo=redis&logoColor=white)](./PeacockXTR/Docs/adr/ADR-003-cache-models-decoupling-and-redis-resilience.md)
[![RabbitMQ 3.13](https://img.shields.io/badge/RabbitMQ-3.13-FF6600?logo=rabbitmq&logoColor=white)](./PeacockXTR/Docs/adr/ADR-005-server-pub-websocket-and-rabbitmq-backplane.md)
[![MinIO / Silo S3](https://img.shields.io/badge/Silo%20(MinIO)-S3%20Object%20Storage-C72E49?logo=minio&logoColor=white)](./PeacockXTR/Docs/adr/ADR-007-zero-trust-minio-upload-and-apisix-storage-proxy.md)
[![Observability](https://img.shields.io/badge/Observability-Prometheus%20%7C%20Grafana%20%7C%20ELK%208.10-F46800?logo=grafana&logoColor=white)](./Midnight)
[![Docker Compose](https://img.shields.io/badge/Docker-Compose-2496ED?logo=docker&logoColor=white)](./Sparkle/deployment/docker-compose.yml)

**A polyglot, production-hardened Discord/Slack-style team collaboration and real-time messaging backend orchestrated as a Git-subtree monorepo.**  
Combines a **Java 21 / Spring Boot 3.5.6** modular monolith core, a **Go 1.23 / Fiber** high-concurrency BFF aggregator, an **Apache APISIX** zero-trust edge gateway, **RabbitMQ-backed server-pub STOMP WebSockets**, **Silo (MinIO) zero-trust direct S3 uploads**, and a **memory-budgeted Prometheus + Grafana + ELK observability stack**.

---

## Overview

**The-App** delivers end-to-end backend infrastructure for real-time team collaboration:
- **Workspaces & RBAC:** Teams, team memberships (`OWNER`, `ADMIN`, `LEADER`, `MEMBER`, `READER`), channels, and scheduled team events.
- **Messaging & Discussions:** Real-time channel chat, 1:1 direct-message private sessions, team posts, nested comment replies, and custom team emojis.
- **Zero-Trust Media Pipeline:** Direct client-to-S3 multipart uploads (`PostPolicy`) with Redis upload tickets, authenticated storage webhooks, and scoped batch presigned downloads.
- **Hardened Realtime Delivery:** Read-only STOMP-over-WebSocket connections authenticated by single-use Redis tickets, pinned to verified single destinations, and backed by RabbitMQ dynamic topic bindings.

> **For interviewers & reviewers:** Start with the high-level diagram below, explore the [System Architecture & Engineering Plan](./ARCHITECTURE.md) for sequence diagrams and scaling strategy, or inspect the 7 Architecture Decision Records inside [PeacockXTR/Docs](./PeacockXTR/Docs/README.md).

---

## High-Level System Architecture

```mermaid
flowchart TB
    CLIENT["Web / Mobile Clients"] -->|"HTTPS / WSS"| CF["Cloudflare Tunnel (cloudflared)"]
    CF --> APISIX["Apache APISIX Edge Gateway (:9080)"]

    APISIX -->|"POST /api/auth/login & /refresh"| XTR["PeacockXTR Core (Java 21 / Spring Boot :8080)"]
    APISIX -->|"GET /ws & /ws-sockjs (Sticky chash)"| XTR
    APISIX -->|"/bff/* (Redis JWT Auth + X-Gateway-Secret)"| BFF["Xcelerator BFF (Go 1.23 / Fiber :8081)"]
    APISIX -->|"/peacock-bucket-public/* & /private/*"| SILO["Silo / MinIO S3 (:9000)"]

    BFF -->|"Concurrent Hydration & Write Forwarding"| XTR

    XTR -->|"JPA + Keyset Cursor Queries"| MYSQL[("MySQL 8.4 (peacockDb)")]
    XTR -->|"Cache* POJOs, Lex ZSET, Idempotency, Tickets"| REDIS[("Redis")]
    XTR -->|"afterCommit() DirectExchange"| RMQ["RabbitMQ 3.13 (the.direct.exchange)"]
    RMQ -->|"Per-Node AnonymousQueue"| XTR

    SILO -->|"Authenticated Webhook (/api/minio/webhook)"| XTR

    subgraph OBSERVABILITY["Midnight Observability Stack (monitoring_network)"]
        PROM["Prometheus (:9090)"] --> GRAF["Grafana (:3000)"]
        FB["Filebeat (peacock_logs)"] --> ES["Elasticsearch 8.10 (:9200)"]
        ES --> KIB["Kibana 8.10 (:5601)"]
    end

    XTR -.->|"/actuator/prometheus"| PROM
    REDIS -.->|"redis-exporter (:9121)"| PROM
    XTR -.->|"/var/log/peacock/*.log"| FB
```

**Deep Dive:** Read the full [ARCHITECTURE.md](./ARCHITECTURE.md) for the complete routing security matrix, 4 end-to-end runtime sequence diagrams, Snowflake & ZSET internals, resource budgets, and multi-phase scaling roadmap.

---

## Monorepo Structure (Git Subtrees)

`The-App` unifies four independent repositories using `git subtree` while keeping root-level orchestration scripts (`reset.sh`, `sync.sh`, `push.sh`).

| Module | Stack | Core Responsibility | Port(s) | Upstream Repo |
| :--- | :--- | :--- | :--- | :--- |
| [`PeacockXTR/`](./PeacockXTR) | Java 21, Spring Boot 3.5.6, Gradle, JPA, Redis, RabbitMQ, MinIO SDK | Modular monolith core: domain services, Snowflake IDs, cache resilience, RabbitMQ-backed STOMP WebSocket push, storage webhook commit | `8080` (internal) | [PeacockXT](https://github.com/xypexw/PeacockXT) |
| [`Xcelerator/`](./Xcelerator) | Go 1.23, Fiber v2, `errgroup`, `singleflight` | Edge-protected BFF: RBAC & header injection, parallel profile & presigned-URL hydration, TTL membership cache, graceful degradation | `8081` (internal) | [Xcelerator](https://github.com/xypexw/Xcelerator) |
| [`Sparkle/`](./Sparkle) | Docker Compose, Apache APISIX 3.9, MySQL 8.4, Redis, Silo (MinIO), RabbitMQ 3.13, Cloudflared, Filebeat | Infrastructure topology, Lua edge JWT/rate-limit rules, MySQL schema & bucket seeding, Cloudflare tunnel, log shipping | `9080` (APISIX), `3307` (MySQL), `15672` (RMQ UI), `9121` (Redis Exporter) | [Sparkle](https://github.com/xypexw/Sparkle) |
| [`Midnight/`](./Midnight) | Prometheus, Grafana, Elasticsearch 8.10.4, Kibana 8.10.4 | Metrics scraping, pre-provisioned dashboards (`spring-boot`, `redis`, `windows`), centralized log indexing & visualization | `9090` (Prom), `3000` (Grafana), `9200` (ES), `5601` (Kibana) | [Midnight](https://github.com/xypexw/Midnight) |

Root helper scripts:
- [`reset.sh`](./reset.sh) — Bootstraps remotes and adds all 4 `git subtree` modules.
- [`sync.sh`](./sync.sh) — Pulls squashed updates from each upstream subtree (`remote-peacock`, `remote-sparkle`, `remote-midnight`, `remote-Xcelerator`) and pushes to `origin main`, opening an editor automatically on merge conflicts.
- [`push.sh`](./push.sh) — Finalizes resolved subtree merge commits and pushes to `origin main`.

---

## Key Engineering Highlights (Interview Deep-Dives)

1. **Zero-Trust Edge Gateway & Perimeter Auth (`Sparkle` + `Xcelerator` + `PeacockXTR`)**  
   Apache APISIX strips untrusted internal headers (`X-User-Id`, `X-Membership-Id`, `X-User-Role`, `X-Team-Id`, `X-Gateway-Secret`), denies internal routes (`/api/minio/*`, `/actuator/*`, `/swagger-ui/*`, `/v3/api-docs/*`) at priority `100`, validates Bearer JWT tokens against Redis session keys (`peacockxt:session:token:<jwt>`), injects trusted identity headers + `X-Gateway-Secret`, and enforces Redis-backed rate limits (`20/min` per IP on auth, `300/min` per user on `/bff/*`, `180/min` per IP on S3 proxies). Xcelerator verifies `X-Gateway-Secret` with constant-time comparison (`subtle.ConstantTimeCompare`). See [ADR-001](./PeacockXTR/Docs/adr/ADR-001-bff-trust-and-gateway-headers.md).

2. **High-Concurrency Go BFF Aggregation (`Xcelerator`)**  
   Read handlers fan out concurrently with `golang.org/x/sync/errgroup` to hydrate messages, posts, comments, and sessions—batching user profile lookups and private S3 presigned download URLs in parallel 100-item chunks (`maxBatchSize = 100`). Secondary hydration failures degrade gracefully so core feeds stay available, while `GetMyMembership` uses `singleflight` + a configurable TTL in-memory cache (`MEMBERSHIP_CACHE_TTL_SEC`) to collapse bursty RBAC lookups.

3. **64-bit Snowflake IDs & Precision-Safe Lexicographical ZSET Pagination (`PeacockXTR`)**  
   Custom `SnowflakeIdGenerator` (`41-bit timestamp delta from 2024-01-01 | 10-bit workerId | 12-bit sequence`) uses a `ReentrantLock` instead of `synchronized` to avoid Java 21 virtual-thread pinning. Because Redis ZSET `double` scores lose integer precision past $2^{53}$, all 7 ZSET index DAOs store 19-digit zero-padded Snowflake IDs (`%019d`) with `score = 0.0` and paginate via `ZREVRANGE` / `ZREVRANGEBYLEX`, falling back to covering composite MySQL keyset indexes (`id < :cursorId ORDER BY id DESC`) without polluting the hot ZSET head. See [ADR-002](./PeacockXTR/Docs/adr/ADR-002-snowflake-id-and-lex-zset-pagination.md).

4. **Decoupled Cache Models, Circuit Breaking & Cold-Cache Protection (`PeacockXTR`)**  
   Redis stores 11 flat `Cache*` POJOs rather than JPA entities (zero `Hibernate6Module` proxy bugs). Every DAO passes through `RedisOperationGuard` (circuit breaker opening for 15s after 5 consecutive failures) with split semantics: `safeWrite` skips retries to prevent stale-write resurrection, while `safeInvalidate` queues failed evictions into a bounded `RedisRetryManager` (`5,000` queue capacity, Java 21 virtual threads). ZSET writes run an atomic Lua `ADD_IF_EXISTS_SCRIPT` so cold-cache writes never poison page-1 reads, and deletions differentiate visible chat tombstones (`Message`, `DirectMessage`) from hidden soft-deletes (`Channel`, `Post`, `Comment`, `Event`, `CustomEmoji`, `Team`). See [ADR-003](./PeacockXTR/Docs/adr/ADR-003-cache-models-decoupling-and-redis-resilience.md) & [ADR-004](./PeacockXTR/Docs/adr/ADR-004-cold-cache-poisoning-and-tombstone-semantics.md).

5. **Hardened Read-Only Server-Pub WebSocket Backplane (`PeacockXTR`)**  
   Clients obtain a 30-second single-use `WS_TICKET` (`POST /bff/ws-ticket`) consumed atomically via `GETDEL` on `/ws` or `/ws-sockjs` upgrade. `WebSocketSecurityService` verifies resource access, pins a single `WS_DESTINATION` per socket, enforces a strict STOMP command whitelist (`CONNECT`, `STOMP`, `SUBSCRIBE`, `UNSUBSCRIBE`, `DISCONNECT`), and throttles frames via a lock-free CAS GCRA limiter (1 frame/3s, burst 6). Cross-node broadcasts flow through RabbitMQ `DirectExchange("the.direct.exchange")` to per-node `AnonymousQueue`s with reference-counted `DynamicBindingInstaller` bindings—zero idle backplane noise. See [ADR-005](./PeacockXTR/Docs/adr/ADR-005-server-pub-websocket-and-rabbitmq-backplane.md) & [WebSocket Docs](./PeacockXTR/Docs/websocket/README.md).

6. **Zero-Trust Direct-to-S3 Uploads & Idempotent Webhooks (`PeacockXTR` + `Sparkle`)**  
   Clients never choose storage keys or commit media via REST. `PublicStorageUploader` and `PrivateStorageUploader` sign offline `us-east-1` S3 `PostPolicy` forms (`{ uploadUrl, fields }`) paired with Redis `UPLOAD_TICKET`s enforcing exact MIME types, metadata tags, and size limits (5 MB avatars, 1 MB emojis, 50 MB private attachments). Clients POST directly through APISIX to Silo/MinIO; Silo triggers an authenticated webhook (`/api/minio/webhook`, constant-time `MessageDigest.isEqual` bearer check) that atomically consumes the ticket, writes a 24-hour `:committed` idempotency marker, commits domain state, or deletes orphaned objects on tampering/failure. See [ADR-007](./PeacockXTR/Docs/adr/ADR-007-zero-trust-minio-upload-and-apisix-storage-proxy.md).

7. **End-to-End Write Idempotency & After-Commit Side-Effect Discipline (`Xcelerator` + `PeacockXTR`)**  
   Every mutating BFF route requires a valid UUID `Idempotency` / `X-Idempotency-Key` header. In PeacockXTR, `@Idempotent` endpoints run through `IdempotencyInterceptor` (`SETNX "STARTED"` with 24h TTL -> `409 Conflict` on in-flight duplicates -> cached HTTP status replay on completion, deleting the key on `>= 400` errors). All Redis mutations and RabbitMQ dispatches execute inside `TransactionSynchronization.afterCommit()` so rolled-back DB transactions never emit phantom events or poisoned cache entries. See [ADR-006](./PeacockXTR/Docs/adr/ADR-006-http-idempotency-and-transactional-after-commit.md).

8. **Memory-Hardened Full-Stack Observability (`Midnight`)**  
   Prometheus (15s scrape interval, 450 MB RAM / `GOMEMLIMIT=320MiB`, 7-day / 1 GB TSDB cap) scrapes Spring Boot Actuator (`/actuator/prometheus`), `redis-exporter`, and `windows-exporter`, feeding pre-provisioned Grafana dashboards (`spring-boot.json`, `redis.json`, `windows.json`). Filebeat ships multiline JVM logs from `/var/log/peacock/*.log` to Elasticsearch 8.10.4 (512 MB JVM heap) and Kibana 8.10.4 (512 MB V8 heap).

---

## Domain Coverage

`PeacockXTR` organizes 13 domain modules over 11 MySQL tables (`user`, `team`, `membership`, `channel`, `message`, `private_session`, `direct_message`, `post`, `comment`, `event`, `custom_emoji` defined in [Database.sql](./Sparkle/deployment/seeds/mysql/Database.sql)):

| Domain Module | BFF Endpoint Prefix (`/bff/*`) | Core Service Prefix (`/api/*`) | Primary Persistence / Store | Realtime Topic |
| :--- | :--- | :--- | :--- | :--- |
| **User & Auth** | `/bff/users/*`, `DELETE /bff/users/me/avatar` | `/api/auth/*`, `/api/v1/users/*` | `user` + Redis `session:token` | — |
| **Team & Channels** | `/bff/teams`, `/bff/teams/:teamId/overview`, `/bff/teams/:teamId/channels` | `/api/v1/teams`, `/api/v1/teams/{teamId}/channels` | `team`, `channel` | `/topic/team.{teamId}` |
| **Membership & RBAC** | `/bff/teams/:teamId/members` | `/api/v1/teams/{teamId}/memberships`, `/api/v1/users/me/memberships` | `membership` | — |
| **Channel Messaging** | `/bff/teams/:teamId/channels/:channelId/messages` | `/api/v1/channels/{channelId}/messages` | `message` | `/topic/channel.{channelId}` |
| **Private Sessions & DM** | `/bff/dm/sessions`, `/bff/dm/sessions/:sessionId/messages` | `/api/v1/private-sessions`, `/api/v1/private-sessions/{sessionId}/messages` | `private_session`, `direct_message` | `/topic/session.{sessionId}` |
| **Posts & Comments** | `/bff/teams/:teamId/posts`, `/bff/teams/:teamId/posts/:postId/comments` | `/api/v1/teams/{teamId}/posts`, `/api/v1/posts/{postId}/comments` | `post`, `comment` | `/topic/team.{teamId}`, `/topic/post.{postId}` |
| **Events & Emojis** | `/bff/teams/:teamId/events`, `/bff/teams/:teamId/emojis` | `/api/v1/teams/{teamId}/events`, `/api/v1/teams/{teamId}/emojis` | `event`, `custom_emoji` | `/topic/team.{teamId}` |
| **Object Storage & Webhook** | `/bff/storage/public/*`, `/bff/storage/private/*` | `/api/v1/public-storage/*`, `/api/v1/private-storage/*`, `/api/minio/webhook` | Silo (MinIO) + `UPLOAD_TICKET` | Delegates to target domain |
| **WebSocket Gateway** | `POST /bff/ws-ticket` | `POST /api/v1/ws-ticket`, `/ws`, `/ws-sockjs` | Redis `WS_TICKET` + RabbitMQ | Server-Pub STOMP |

---

## Quick Start (Docker Compose)

### Prerequisites
- **Docker** and **Docker Compose v2**
- **Git**

### 1. Clone the Monorepo
```bash
git clone https://github.com/xypexw/The-App.git
cd The-App
```

### 2. Start the Application & Infrastructure Stack (`Sparkle`)
Create `Sparkle/deployment/.env` with your local secrets (never commit `.env` files):

```env
REDIS_PASSWORD=<your-strong-redis-password>
MINIO_WEBHOOK_SECRET=<your-minio-webhook-secret>
BFF_GATEWAY_SECRET=<your-shared-gateway-secret>
MINIO_PUBLIC_BASE_URL=
PROMETHEUS_HOST=<monitoring-host-or-ip>
```

Then build and launch the stack:
```bash
cd Sparkle/deployment
docker compose up -d --build
```

`minio-init` automatically creates `peacock-bucket-public` and `peacock-bucket-private`, seeds initial public assets from `Sparkle/deployment/seeds/public_bucket/`, and registers webhook events on both buckets. MySQL initializes `peacockDb` from `Sparkle/deployment/seeds/mysql/Database.sql`.

### 3. Start the Observability Stack (`Midnight`, Optional)
Create `Midnight/.env` pointing to your application host and Windows host exporter:

```env
APP_HOST=<app-host-ip-or-host.docker.internal>
WINDOWS_HOST=<windows-host-ip-or-host.docker.internal>
```

Then start Prometheus, Grafana, Elasticsearch, and Kibana:
```bash
cd Midnight
docker compose up -d
```

### 4. Verify Endpoints

| Service | Address | Notes |
| :--- | :--- | :--- |
| **APISIX Public Entrypoint** | `http://localhost:9080` | All `/api/auth/*`, `/bff/*`, `/ws`, and `/peacock-bucket-*` traffic |
| **Xcelerator BFF Health** | `http://localhost:8081/health` *(internal)* | Reports BFF status and upstream PeacockXTR `/actuator/health` connectivity |
| **RabbitMQ Management UI** | `http://localhost:15672` | Inspect `the.direct.exchange` and dynamic per-node bindings |
| **Silo / MinIO Console** | `http://127.0.0.1:9001` | Loopback-only S3 console |
| **Prometheus** | `http://localhost:9090` | Scrapes PeacockXTR, Redis Exporter (`:9121`), and Windows Exporter |
| **Grafana** | `http://localhost:3000` | Pre-provisioned dashboards (`spring-boot`, `redis`, `windows`) |
| **Elasticsearch / Kibana** | `http://localhost:9200` / `http://localhost:5601` | Multiline PeacockXTR log exploration via Filebeat |

---

## Monorepo Subtree Workflow

If you update any individual sub-repository (`PeacockXT`, `Xcelerator`, `Sparkle`, `Midnight`), sync the monorepo cleanly from the root directory:

```bash
# Pull squashed changes from all 4 subtree remotes and push to origin/main
./sync.sh

# If a subtree merge conflicts, resolve in your editor and run:
./push.sh
```

*(Run `./reset.sh` only when initializing subtree remotes and prefixes on a fresh repository.)*

---

## Documentation & ADR Index

- **Root System Architecture & Scaling Plan:** [ARCHITECTURE.md](./ARCHITECTURE.md)
- **PeacockXTR Core Docs Index:** [PeacockXTR/Docs/README.md](./PeacockXTR/Docs/README.md)
- **PeacockXTR Modular Monolith Topology:** [PeacockXTR/Docs/ARCHITECTURE.md](./PeacockXTR/Docs/ARCHITECTURE.md)
- **WebSocket Gateway & Realtime Data Flow:** [PeacockXTR/Docs/websocket/README.md](./PeacockXTR/Docs/websocket/README.md)
- **AsyncAPI 3.0.0 Realtime Contract:** [PeacockXTR/Docs/asyncapi.yaml](./PeacockXTR/Docs/asyncapi.yaml)
- **Architecture Decision Records (ADRs):**
  - [ADR-001: BFF Trust Model & Gateway-Injected Identity Headers](./PeacockXTR/Docs/adr/ADR-001-bff-trust-and-gateway-headers.md)
  - [ADR-002: 64-bit Snowflake ID Generation & Lexicographical ZSET Cursor Pagination](./PeacockXTR/Docs/adr/ADR-002-snowflake-id-and-lex-zset-pagination.md)
  - [ADR-003: Cache Models Decoupling & Redis Resilience Architecture](./PeacockXTR/Docs/adr/ADR-003-cache-models-decoupling-and-redis-resilience.md)
  - [ADR-004: Cold-Cache Poisoning Protection & Tombstone vs. Soft-Delete Semantics](./PeacockXTR/Docs/adr/ADR-004-cold-cache-poisoning-and-tombstone-semantics.md)
  - [ADR-005: Server-Pub WebSocket Architecture & RabbitMQ Backplane](./PeacockXTR/Docs/adr/ADR-005-server-pub-websocket-and-rabbitmq-backplane.md)
  - [ADR-006: HTTP Idempotency & After-Commit Side-Effect Discipline](./PeacockXTR/Docs/adr/ADR-006-http-idempotency-and-transactional-after-commit.md)
  - [ADR-007: Zero-Trust MinIO Direct Upload, Authenticated Webhook & APISIX Storage Proxy](./PeacockXTR/Docs/adr/ADR-007-zero-trust-minio-upload-and-apisix-storage-proxy.md)
