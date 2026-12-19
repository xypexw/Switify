# ADR-003: Cache Models Decoupling & Redis Resilience Architecture

- **Status:** Accepted
- **Date:** 2026-11-28
- **Components:** `infrastructure/cache/models/*`, `configuration/RedisConfig.java`, `configuration/JacksonConfig.java`, `infrastructure/cache/RedisOperationGuard.java`, `infrastructure/cache/RedisBatch.java`, `service/RedisRetryManager.java`

---

## Context

Previously, Redis DAOs serialized JPA `@Entity` classes directly using Jackson with `Hibernate6Module`. This caused:
- `MismatchedInputException` on cache read when lazy JPA proxies serialized as bare foreign-key IDs instead of nested objects.
- Tight coupling between persistence schema annotations and Redis serialization formats.
- Cascading HTTP 500s or 15–30s request stalls when Redis degraded.
- Unbounded retry queues risking JVM heap exhaustion during prolonged Redis outages.

## Decision

### 1. 1:1 Flat `Cache*` POJO Layer
Created a single dedicated package `com.github.peacockxt.infrastructure.cache.models` containing **11 flat POJOs** mirroring MySQL columns 1:1 with scalar foreign keys (no JPA annotations, no lazy proxies):
- `CacheUser`, `CacheTeam`, `CacheMembership`, `CacheChannel`, `CacheMessage`, `CachePrivateSession`, `CacheDirectMessage`, `CachePost`, `CacheComment`, `CacheEvent`, `CacheCustomEmoji`.
- `RedisConfig` defines a dedicated typed `RedisTemplate<String, Cache*>` bean per model using `Jackson2JsonRedisSerializer<>(redisMapper, Cache*.class)` with `StringRedisSerializer` for keys/hash-keys. `Hibernate6Module` is completely removed from `RedisConfig`.
- `JacksonConfig` registers `BlackbirdModule` and `JavaTimeModule`, disables `SerializationFeature.WRITE_DATES_AS_TIMESTAMPS` (ISO-8601 date/time strings), and disables `FAIL_ON_UNKNOWN_PROPERTIES`.
- `CacheUser` intentionally **omits** the Argon2id `password` hash (`UserProvider.toCacheUser` leaves `password` null so credential hashes are never persisted into Redis).

### 2. Circuit Breaker & Split Write/Invalidate Semantics (`RedisOperationGuard`)
All Redis DAO operations pass through `RedisOperationGuard`:
- **Circuit Breaker:** Opens for `15,000 ms` (`OPEN_WINDOW_MS`) after `5` consecutive Redis failures (`FAILURE_THRESHOLD`). While open, calls fast-fail immediately without waiting on network timeouts. Resets to `0` on the first successful operation after the open window.
- **`safeRead(action, fallbackValue, actionName)`:** Returns `fallbackValue` (`null`, `emptyList`, `emptySet`, `false`) on failure or open circuit so Read Services transparently fall back to MySQL.
- **`safeWrite(action, actionName)`:** Best-effort cache population/update. On failure or open circuit, logs and **skips retry** (never enqueues stale writes to `RedisRetryManager`, preventing stale data from overwriting newer DB state later).
- **`safeInvalidate(action, actionName)`:** Cache deletion (`DEL`, `ZREM`, `SREM`, `HDEL`). On failure or open circuit, delegates to `RedisRetryManager.execute(action)` so stale cache keys are evicted once Redis recovers.

### 3. Bounded Retry Queue (`RedisRetryManager`)
- Uses a bounded `LinkedBlockingQueue<>(5_000)` (`MAX_QUEUE_SIZE = 5,000`) to protect JVM heap.
- Drained by `@Scheduled(fixedDelay = 5_000)` processing up to `BATCH_SIZE = 100` tasks per cycle, with `MAX_RETRIES = 3` attempts before dropping with an error log.
- `executeAsync(command)` spawns Java 21 virtual threads (`Thread.ofVirtual().name("redis-backfill-", ...)`).

### 4. Chunked Pipelined Batching (`RedisBatch`)
- `multiSetWithTtl`: Pipelines `SETEX` commands in chunks of `CHUNK_SIZE = 250` with a `FALLBACK_TTL_SECONDS = 3600L` safety net if TTL is null/non-positive.
- `multiSetRemove` / `multiSetRemovePairs`: Pipelines `SREM` in chunks of `250`.

### 5. Map-Based Batch Hydration in Read Services
All Read Services hydrate batch details via a `Map<Long, Cache*>` pool rather than positional list indexing:
1. `multiGet` from Redis -> populate `pool` skipping `null` entries (gracefully handles partial hits and open-circuit `emptyList()`).
2. Compute `missingIds` -> query MySQL `WHERE id IN (:missingIds)` -> populate `pool` and write missing items back via `RedisBatch.multiSetWithTtl`.
3. Assemble final ordered list by iterating original ordered IDs and looking up `pool.get(id)`.

## Invariants

- `infrastructure/cache/*` must have **zero imports** from `com.github.peacockxt.models.*`.
- Every `RedisKey` entry specifies a base TTL; DAOs add jitter (`0..1799s` via `ThreadLocalRandom`) on writes to spread expiration storms.
- `RedisConfig` `longRedisTemplate` uses `Jackson2JsonRedisSerializer<>(redisMapper, Long.class)` so 64-bit IDs always deserialize as `Long`.

## Consequences

- **Pros:** Zero Hibernate proxy serialization bugs, clean decoupling, graceful MySQL degradation during Redis outages, predictable memory bounds.
- **Cons:** Explicit `Entity -> Cache*` builder mapping in services/providers (deliberately kept inline to avoid introducing extra mapper layers).
