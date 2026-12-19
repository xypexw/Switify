# Module: User & Authentication (`user`)

> **Scope:** Login, JWT access/refresh token issuance, user profile caching, presence tracking, and avatar deletion (`DELETE /api/auth/delete-avatar`).
> **Avatar Uploads:** Zero-Trust WebP avatar updates are initiated via [PublicStorageController](../Storage/README.md) (`POST /api/v1/public-storage/upload-policy` with `type="USER_AVATAR"`) and committed exclusively by `MinioWebhookService` upon successful MinIO upload (`POST /api/auth/setting-avatar` has been removed).

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Controller | `controller/AuthController.java`, `controller/UserController.java` | `/api/auth` endpoints (`login`, `refresh`, `delete-avatar`) and `/api/v1/users` single/bulk profile read endpoints |
| Service | `service/user/UserLoginService.java`, `service/user/ReadUserService.java` | Auth/JWT/token refresh and batch-cached user lookup (anti-N+1, PII-safe projection) |
| Service | `service/storage/AvatarService.java` | Persists `user.avatar_url` (invoked by webhook or delete endpoint), evicts `USER_PROFILE`, and deletes old `avatars/{userId}/*` objects from MinIO |
| Access Guard | `security/guard/AccessGuard.java` | `requireActiveCaller(userId)` (`401`/`403`) & `requireActiveTargetUser(targetId)` |
| Pure Provider | `service/provider/UserProvider.java` | Read-only cached `findById(userId)` and shared `toCacheUser` mapper (omits `password` hash) |
| Security | `security/JwtService.java`, `configuration/PasswordConfig.java` | HS256 JWT minting, Argon2id `PasswordEncoder` |
| Cache DAO | `infrastructure/cache/UserSessionRedisDao.java` | Manages `USER_PROFILE` (single + batch `MGET`/pipelined warm), `USER_MAPPING_USERNAME`, `SESSION_TOKEN`, `REFRESH_TOKEN`, and `USER_ONLINE` (single + batch `MGET`) |
| Cache Model | `infrastructure/cache/models/CacheUser.java` | 1:1 flat mirror of `user` table (never caches `password` hash) |
| Repository | `repository/implementation/UserRepository.java` | `getUserByUserId`, `getUserByUserName`, `findByUserIdIn` |
| Entity | `models/User.java` | MySQL `user` table (`idx_username_unique` on `user_name`) |

---

## 2. REST API Contract

Base path: `/api/auth`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `POST` | `/api/auth/login` | No | — | `LoginRequest(username, password)` | `200 OK` -> `TokenResponse(accessToken, refreshToken)` |
| `POST` | `/api/auth/refresh` | No | — | `RefreshTokenRequest(refreshToken)` | `200 OK` -> `TokenResponse(accessToken, refreshToken)` |
| `DELETE` | `/api/auth/delete-avatar` | **Yes** | `X-Idempotency-Key`, `X-User-Id` | — | `200 OK` (empty body) |

Base path: `/api/v1/users`

| Method | Path | `@Idempotent` | Required Headers | Request / Query | Response |
| :--- | :--- | :---: | :--- | :--- | :--- |
| `GET` | `/api/v1/users/{userId}` | No | `X-User-Id` *(bound `required = false`; returns `401` if missing)* | — | `200 OK` -> `UserResponse` (`email` populated only when `userId == X-User-Id`; `404 NOT_FOUND` for unknown/`DELETED`; never exposes `password`/`systemRole`/`config`) |
| `GET` | `/api/v1/users` | No | `X-User-Id` *(bound `required = false`; returns `401` if missing)* | `?userIds=1,2,3` (max `100`) | `200 OK` -> `List<UserResponse>` (deduplicated, ordered, omits unknown/`DELETED` IDs) |

---

## 3. Redis Keys & TTLs (`UserSessionRedisDao`)

| `RedisKey` | Pattern | Type | Base TTL | Jitter | Notes |
| :--- | :--- | :--- | :--- | :---: | :--- |
| `USER_PROFILE` | `peacockxt:user:{userId}:profile` | `VALUE` (`CacheUser`) | `7 days` | `+0..1799s` | Populated on login & `UserProvider.findById()` cache miss (never stores `password`) |
| `USER_MAPPING_USERNAME` | `peacockxt:user:mapping:username:{username}` | `VALUE` (`Long`) | `7 days` | `+0..1799s` | Username -> `userId` lookup cache |
| `SESSION_TOKEN` | `peacockxt:session:token:{accessToken}` | `VALUE` (`String` userId) | `15 min` | None | Matches `ACCESS_TOKEN_EXP = 900_000 ms` |
| `REFRESH_TOKEN` | `peacockxt:session:refresh_token:{refreshToken}` | `VALUE` (`String` userId) | `7 days` | None | Matches `REFRESH_TOKEN_EXP = 604_800_000 ms` |
| `USER_ONLINE` | `peacockxt:user:{userId}:online` | `VALUE` (`String` epoch ms) | `10 sec` | None | Heartbeat-based online presence indicator |

---

## 4. Internal Execution Flows

### 4.1 Login Flow (`UserLoginService.login`)

```mermaid
sequenceDiagram
    participant Client as Client / BFF
    participant Ctrl as AuthController
    participant Svc as UserLoginService
    participant DB as UserRepository (MySQL)
    participant JWT as JwtService
    participant Redis as UserSessionRedisDao

    Client->>Ctrl: POST /api/auth/login {username, password}
    Ctrl->>Svc: login(request)
    Svc->>Svc: Reject null/blank username or password -> 401 (anti-NPE & anti-enumeration)
    Svc->>DB: getUserByUserName(username)
    Svc->>Svc: Argon2id passwordEncoder.matches(raw, hash)
    alt Invalid credentials
        Svc-->>Client: 401 Unauthorized (AppException)
    end
    Svc->>Svc: Check UserStatus.isBlocked (BANNED, DELETED, SUSPENDED, INACTIVE)
    alt Account blocked
        Svc-->>Client: 403 Forbidden (AppException)
    end
    Svc->>JWT: generateAccessToken(userId, username, systemRole, 15m)
    Svc->>JWT: generateRefreshToken(userId, 7d)
    Svc->>Redis: saveUserProfile(userId, CacheUser)
    Svc->>Redis: saveSessionToken(userId, accessToken)
    Svc->>Redis: saveRefreshToken(userId, refreshToken)
    Svc-->>Client: 200 OK {accessToken, refreshToken}
```

- **Anti-Enumeration & Status Guard:** Null/blank credentials return the exact same `401 Unauthorized` as wrong passwords, and `BLOCKED_STATUSES` (`BANNED`, `DELETED`, `SUSPENDED`, `INACTIVE`) is checked **after** password verification so unauthenticated callers cannot probe whether an account is banned.

### 4.2 Token Refresh Flow (`UserLoginService.refresh`)
1. Rejects `null` or blank `refreshToken` immediately with `403 Forbidden` before touching Redis (prevents querying the literal key `peacockxt:session:refresh_token:null`).
2. Reads `userIdStr = userSessionRedisDao.getUserIdByRefreshToken(refreshToken)` from `REFRESH_TOKEN`; if `null` -> throws `403 Forbidden`.
3. Loads `User` from `userRepository.getUserByUserId(userId)`; if `null` or `status` is in `BLOCKED_STATUSES` (`BANNED`, `DELETED`, `SUSPENDED`, `INACTIVE`) -> throws `403 Forbidden` (defense-in-depth).
4. Mints a new 15-minute `accessToken` via `JwtService`, persists it to `SESSION_TOKEN`, and returns `{ newAccessToken, refreshToken }` (refresh token is reused, not rotated).

### 4.3 Avatar Lifecycle & Old Object Cleanup (`AvatarService` + MinIO Webhook)
- **Avatar Update (Webhook-only):** Client requests a locked `image/webp` (max 5 MB) `UploadPolicyResponse` from `POST /api/v1/public-storage/upload-policy` (`type="USER_AVATAR"`), uploads directly to `uploadUrl` (`/peacock-bucket-public`), and MinIO triggers `POST /api/minio/webhook` -> `MinioWebhookService` -> `avatarService.updateAvatarLink(objectKey, userId)`.
- **Avatar Delete (`DELETE /api/auth/delete-avatar`):** Calls `avatarService.deleteAvatarLink(userId)`, resetting `avatar_url = ""` (throws `404 NOT_FOUND` if user does not exist).
- **Automatic MinIO Cleanup (`afterCommit`):** Both `updateAvatarLink` and `deleteAvatarLink` capture `oldAvatarUrl` before saving MySQL, then inside `afterCommit()` evict `USER_PROFILE` (`safeInvalidate`) and call `publicStorageUploader.deleteObject(oldAvatarUrl)` **only if** `oldAvatarUrl` starts with `"avatars/"` (seeded assets like `default_avatar.webp` are protected).

### 4.4 Cross-Domain Read-Through & Anti-N+1 User Reads (`UserProvider` & `ReadUserService`)
- `UserProvider.findById(userId)`: Checks `USER_PROFILE` -> on miss, queries MySQL -> maps to `CacheUser` via `toCacheUser` (omitting `password`) -> writes back to Redis (`safeWrite`) -> returns `Optional<CacheUser>`.
- `ReadUserService` (`getUserById`, `getUsersByIds`): Authenticates caller via `accessGuard.requireActiveCaller(requesterId)` (`401`/`403`), deduplicates up to `100` `userIds` (`400 VALIDATION_ERROR` if `> 100`), executes batch Redis `MGET` (`getUserProfileBatch`), falls back with a single `findByUserIdIn` SQL query for misses, skips `DELETED` rows (no cache pollution; single-read returns `404 NOT_FOUND`), batch-warms Redis via `saveUserProfileBatch`, checks presence in batch via `getOnlineUserIdsBatch`, and projects to `UserResponse` (`email` returned only for self, never exposing `password`, `systemRole`, or `config`).

---

## 5. Realtime Event Contract (RabbitMQ / WebSocket)

- **Published Events:** None currently dispatched by `UserLoginService` or `AvatarService`.
- **Reserved Destination:** `WebsocketDestination.USER` (`/topic/user.{userId}`) is reserved for personal user-level notifications.

---

## 6. Known Invariants & Caveats

- `UserLoginService.login` and `refresh` rely on Redis for `REFRESH_TOKEN` validation: if Redis is down or flushed, `refresh` returns `403 Forbidden` and forces re-login.
- `JwtService` signs tokens with HS256 using `${secretKey}`. Refresh tokens carry only `sub = userId` (used by APISIX for rate limiting).
