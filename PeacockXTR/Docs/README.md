# PeacockXTR Technical Documentation

> **Audience:** Backend engineers and AI coding agents.
> **Style:** Modular-monolith reference + Architecture Decision Records (ADRs). Every endpoint, Redis key, MySQL index, policy check, and event routing contract documented here reflects the current codebase.

---

## AI Agent Quick-Start Guide

When working on a task in PeacockXTR, read in this order to minimize context usage and avoid breaking invariants:

1. Read [ARCHITECTURE.md](./ARCHITECTURE.md) for the layered modular-monolith rules, shared primitives, and global invariants.
2. Read the relevant [ADR](./adr/) before modifying IDs, Redis DAOs, caching, pagination, idempotency, or event publishing.
3. Read **only** the target domain's `Docs/modules/<domain>/README.md` before changing a feature flow.

### Scope Notes
- **Object Storage & MinIO Webhook** is documented in [ADR-007](./adr/ADR-007-zero-trust-minio-upload-and-apisix-storage-proxy.md) and [modules/Storage](./modules/Storage/README.md).
- **WebSocket Gateway & Server-Pub Backplane** is fully documented in [websocket/README.md](./websocket/README.md) and [ADR-005](./adr/ADR-005-server-pub-websocket-and-rabbitmq-backplane.md).

---

## Architecture & ADRs

| Document | Focus |
| :--- | :--- |
| [ARCHITECTURE.md](./ARCHITECTURE.md) | Stack, package topology, modular-monolith layer rules, shared infrastructure, global invariants |
| [asyncapi.yaml](./asyncapi.yaml) | AsyncAPI 3.0.0 contract for all Server-Pub WebSocket `SocketEvent<T>` payloads and `/topic/*` destinations |
| [ADR-001: BFF Trust Model & Gateway Headers](./adr/ADR-001-bff-trust-and-gateway-headers.md) | Why Spring Security permits requests and trusts APISIX/BFF-injected `X-User-Id` while `AccessGuard` verifies authoritative team/resource access |
| [ADR-002: 64-bit Snowflake ID & Lexicographical ZSET Pagination](./adr/ADR-002-snowflake-id-and-lex-zset-pagination.md) | Custom 64-bit Snowflake (`ReentrantLock`), 19-digit zero-padded ZSET members, `ZREVRANGEBYLEX`, MySQL cursor fallback |
| [ADR-003: Cache Models Decoupling & Redis Resilience](./adr/ADR-003-cache-models-decoupling-and-redis-resilience.md) | 1:1 `Cache*` POJOs (no JPA entities in Redis), per-type `RedisTemplate`, `RedisOperationGuard` circuit breaker, `RedisBatch`, `RedisRetryManager` |
| [ADR-004: Cold-Cache Poisoning & Tombstone vs. Soft-Delete](./adr/ADR-004-cold-cache-poisoning-and-tombstone-semantics.md) | Atomic Lua `ADD_IF_EXISTS_SCRIPT`, ZSET trimming + jittered TTL, chat Tombstones vs. catalog soft-deletes |
| [ADR-005: Server-Pub WebSocket & RabbitMQ Backplane](./adr/ADR-005-server-pub-websocket-and-rabbitmq-backplane.md) | All-domain Server-Pub architecture over RabbitMQ Direct Exchange (`the.direct.exchange`) and per-node `AnonymousQueue` dynamic bindings |
| [ADR-006: HTTP Idempotency & After-Commit Side Effects](./adr/ADR-006-http-idempotency-and-transactional-after-commit.md) | `@Idempotent` + `IdempotencyInterceptor`, `MDCLogFilter`, `TransactionSynchronization.afterCommit()` discipline |
| [ADR-007: Zero-Trust MinIO Upload & APISIX Storage Proxy](./adr/ADR-007-zero-trust-minio-upload-and-apisix-storage-proxy.md) | Standard S3 `UploadPolicyResponse` (`{ uploadUrl, fields }`), Redis `UPLOAD_TICKET`, idempotent authenticated MinIO webhook commit, APISIX S3 V4 proxy |
| [ADR-008: AccessGuard, Pure Data Providers & 3-State Membership](./adr/ADR-008-access-guard-pure-providers-and-membership-lifecycle.md) | Centralized `AccessGuard` choke point, pure read-only `*Provider`s, semantic `AppException` / `ErrorCode` contract, and `ACTIVE`/`PENDING`/`DELETED` membership lifecycle |

---

## Domain Modules (Modular Monolith)

| Module | Base API Prefix | Primary Persistence | Primary Cache DAO | Realtime Pub | Doc |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **User & Auth** | `/api/auth`, `/api/v1/users` | `user` | `UserSessionRedisDao` | None | [modules/user](./modules/user/README.md) |
| **Team** | `/api/v1/teams` | `team` | `TeamChannelRedisDao` | `TEAM` | [modules/team](./modules/team/README.md) |
| **Membership & RBAC** | `/api/v1/teams/{teamId}/memberships`, `/api/v1/users/me/memberships` | `membership` | `MembershipRedisDao` | None | [modules/membership](./modules/membership/README.md) |
| **Channel** | `/api/v1/teams/{teamId}/channels` | `channel` | `TeamChannelRedisDao` | `TEAM` | [modules/channel](./modules/channel/README.md) |
| **Message** | `/api/v1/channels/{channelId}/messages` | `message` | `MessageRedisDao` | `CHANNEL` | [modules/message](./modules/message/README.md) |
| **Private Session** | `/api/v1/private-sessions`, `/api/v1/users/me/private-sessions` | `private_session` | `PrivateSessionRedisDao` | None | [modules/privatesession](./modules/privatesession/README.md) |
| **Direct Message** | `/api/v1/private-sessions/{sessionId}/messages` | `direct_message` | `DirectMessageRedisDao` | `PRIVATE_SESSION` | [modules/directmessage](./modules/directmessage/README.md) |
| **Post** | `/api/v1/teams/{teamId}/posts` | `post` | `PostRedisDao` | `TEAM` | [modules/post](./modules/post/README.md) |
| **Comment** | `/api/v1/posts/{postId}/comments` | `comment` | `CommentRedisDao` | `POST` | [modules/comment](./modules/comment/README.md) |
| **Event** | `/api/v1/teams/{teamId}/events` | `event` | `EventRedisDao` | `TEAM` | [modules/event](./modules/event/README.md) |
| **Custom Emoji** | `/api/v1/teams/{teamId}/emojis` | `custom_emoji` | `EmojiRedisDao` | `TEAM` | [modules/emoji](./modules/emoji/README.md) |
| **Object Storage & Webhook** | `/api/v1/public-storage`, `/api/v1/private-storage`, `/api/minio/webhook` | MinIO (`Silo`) + `UPLOAD_TICKET` | `Public/PrivateStorageUploader` | Delegates to target domain | [modules/Storage](./modules/Storage/README.md) |
| **WebSocket** | `/ws`, `/ws-sockjs`, `/api/v1/ws-ticket` | `WS_TICKET` (30s Redis) | `WsTicketHandshakeInterceptor` + `WebSocketBindingInterceptor` | Server-Pub STOMP | [websocket](./websocket/README.md) |
