# Module: WebSocket Gateway & Realtime Data Flow (`websocket`)

> **Scope:** Read-only STOMP-over-WebSocket realtime delivery pipeline, single-use ticket issuance & handshake authorization, lock-free GCRA inbound rate limiting, dynamic RabbitMQ backplane bindings, and server-pub fan-out across application nodes.

---

## 1. Component Map

| Layer | Class / File | Responsibility |
| :--- | :--- | :--- |
| Ticket Controller | `controller/WsTicketController.java` | Validates active caller via `AccessGuard.requireActiveCaller(userId)` (`401`/`403`) and issues short-lived single-use tickets (`POST /api/v1/ws-ticket`, 30s TTL in Redis) |
| Configuration | `configuration/WebSocketConfig.java` | Registers `/ws` & `/ws-sockjs`, in-memory broker (`/topic`, `/queue`), 15s heartbeats, transport limits, inbound interceptor |
| Handshake Gatekeeper | `filter/websocket/WsTicketHandshakeInterceptor.java` | Fail-fast query check, atomic `GETDEL` ticket consumption, resource authorization, session attribute seeding |
| Security Service | `filter/websocket/WebSocketSecurityService.java` | Thin adapter delegating `USER`, `TEAM`, `CHANNEL`, `POST`, and `PRIVATE_SESSION` handshake authorization to `AccessGuard` (rejects `PENDING`, `DELETED`, and non-members with `403`) |
| Inbound Interceptor | `filter/websocket/WebSocketBindingInterceptor.java` | Command whitelist (`CONNECT`, `STOMP`, `SUBSCRIBE`, `UNSUBSCRIBE`, `DISCONNECT`), lock-free CAS GCRA rate limiter, dynamic MQ bind/unbind & disconnect cleanup |
| MQ Backplane | `configuration/RabbitMQDirectConfig.java`, `infrastructure/messagequeue/LocalEventDispatcher.java`, `DynamicBindingInstaller.java`, `DirectMessageListener.java` | `afterCommit()` RabbitMQ publishing to `the.direct.exchange`, per-node `AnonymousQueue` ref-counted bindings, `InternalEvent` -> `SocketEvent` push |
| Destinations | `infrastructure/constants/WebsocketDestination.java` | Canonical pattern mapping shared by WS handshake, STOMP subscribe, and RabbitMQ routing keys |
| Gateway Config | `Sparkle/deployment/apisix/apisix.yaml` | Route 4 (`/api/v1/ws-ticket`, Redis JWT-session verified) & Route 2 (`/ws`, `/ws-sockjs`, `/ws/*`, `enable_websocket: true`, IP chash sticky) |

---

## 2. Architecture Principles (Read-Only Push + Single-Destination Session)

1. **Read-Only STOMP Channel:** Clients **never** send business mutations over WebSocket (`SEND`, `ACK`, `NACK`, transactions throw `MessageDeliveryException`). All state writes arrive via REST -> MySQL commit -> RabbitMQ backplane -> server push.
2. **One Connection = One Verified Destination:** Each WebSocket handshake validates and pins **one exact `allowedDestination`** (e.g., `/topic/channel.7650002000001`) into `WebSocketSession` attributes (`WS_DESTINATION`). Any STOMP `SUBSCRIBE` to a different destination immediately terminates the connection.
3. **Zero Idle Backplane Noise:** Each backend node attaches an ephemeral `AnonymousQueue` (`nodeQueue`) to `DirectExchange("the.direct.exchange")`, and `DynamicBindingInstaller` only binds a routing key while local subscriber ref-count `> 0`.

---

## 3. End-to-End WebSocket Data Flow

### 3.1 Phase 1 — Ticket Issuance & HTTP Upgrade Handshake

```mermaid
sequenceDiagram
    participant C as Client
    participant A as APISIX Gateway
    participant T as WsTicketController
    participant R as Redis (WS_TICKET)
    participant H as WsTicketHandshakeInterceptor
    participant S as WebSocketSecurityService
    participant W as WebSocketTransport / STOMP

    C->>A: 1. POST /api/v1/ws-ticket (+ Bearer JWT)
    A->>A: Verify peacockxt:session:token:<jwt> -> inject X-User-Id
    A->>T: Forward /api/v1/ws-ticket
    T->>T: Validate via AccessGuard.requireActiveCaller(userId) (401/403 if invalid)
    T->>R: SET peacockxt:ws_ticket:{uuid} = "{userId}" (TTL 30s)
    T-->>C: 200 OK { ticket, expiresInSeconds: 30 }

    C->>A: 2. GET /ws?ticket={uuid}&destination={TYPE}&targetId={id} (Upgrade: websocket)
    A->>H: Route 2 (enable_websocket: true) -> beforeHandshake()
    H->>H: Step 1: Fail-fast validate params (ticket, WebsocketDestination enum, targetId != USER)
    Note over H,R: Malformed params reject 400/401 BEFORE consuming ticket
    H->>R: Step 2: Atomic GETDEL peacockxt:ws_ticket:{uuid}
    alt Missing / expired / already used
        H-->>C: 401 Unauthorized (abort upgrade)
    end
    H->>S: Step 3: Authorize userId for (destinationType, targetId)
    alt Unauthorized resource
        H-->>C: 403 Forbidden (abort upgrade)
    end
    H->>H: Step 4: Seed WS_USER_ID, WS_DESTINATION, WS_RATE_LIMIT=AtomicLong(0)
    H-->>W: Upgrade OK (101 Switching Protocols)
```

### 3.2 Phase 2 — STOMP Lifecycle, GCRA Rate Limit & Dynamic RabbitMQ Binding

```mermaid
sequenceDiagram
    participant C as WebSocket Client
    participant I as WebSocketBindingInterceptor
    participant D as DynamicBindingInstaller
    participant RMQ as RabbitMQ (the.direct.exchange)
    participant B as Spring SimpleBroker (/topic, /queue)

    C->>I: CONNECT / STOMP (within 15s timeToFirstMessage)
    I->>I: Allow command & run lock-free CAS GCRA (1 frame/3s, burst max 6)
    I->>B: Forward CONNECT -> CONNECTED (heartbeat 15s,15s)

    C->>I: SUBSCRIBE destination=/topic/channel.{id}
    I->>I: Verify ALLOWED_COMMANDS & GCRA limit
    I->>I: Check destination == sessionAttributes[WS_DESTINATION]
    Note over I: Mismatch -> throw MessageDeliveryException -> ERROR frame + close socket
    alt activeBindings.putIfAbsent(sessionId, destination) == null
        I->>D: subscribeToRoutingKey(destination)
        opt ConcurrentHashMap ref-count 0 -> 1
            D->>RMQ: amqpAdmin.declareBinding(nodeQueue -> the.direct.exchange, key=destination)
        end
    end
    I->>B: Register STOMP subscription

    Note over C,I: Client SEND / ACK / flood (>6 burst frames or heartbeat <3s avg)
    I-->>C: Throw MessageDeliveryException -> STOMP ERROR + disconnect

    C--xI: UNSUBSCRIBE or SessionDisconnectEvent
    I->>D: unbind(sessionId) -> unsubscribeFromRoutingKey(destination)
    opt Ref-count drops 1 -> 0
        D->>RMQ: amqpAdmin.removeBinding(nodeQueue -> the.direct.exchange, key=destination)
    end
```

### 3.3 Phase 3 — Server-Pub Event Fan-Out (Node A Write -> Node B Push)

```mermaid
flowchart LR
    REST["REST Write on Node A (@Transactional)"] --> DB["MySQL Commit"]
    DB -->|"TransactionSynchronization.afterCommit()"| DISP["LocalEventDispatcher.dispatchToRabbitMQ()"]
    DISP -->|"InternalEvent{eventType, payload, destination}"| EX["RabbitMQ DirectExchange: the.direct.exchange"]
    EX -->|"Matched Dynamic Bindings"| QA["Node A nodeQueue"]
    EX -->|"Matched Dynamic Bindings"| QB["Node B nodeQueue"]
    QB --> LIST["DirectMessageListener (@RabbitListener)"]
    LIST -->|"SocketEvent{eventType, timestamp, data}"| SIMP["SimpMessagingTemplate.convertAndSend(destination, socketEvent)"]
    SIMP --> BROKER["Spring SimpleBroker -> Outbound WebSocket Clients"]
```

---

## 4. Endpoints, Destinations & Wire Envelopes

### 4.1 Connection Endpoints & Query Parameters
- **Ticket Issue:** `POST /api/v1/ws-ticket` (requires APISIX Bearer auth -> `X-User-Id`; validates via `AccessGuard.requireActiveCaller(userId)` rejecting non-positive/unknown users with `401 UNAUTHORIZED` and blocked users with `403 FORBIDDEN` before writing to Redis) -> returns `{ "ticket": "<uuid>", "expiresInSeconds": 30 }`.
- **Native WebSocket Upgrade:** `/ws?ticket=<uuid>&destination=<ENUM>&targetId=<snowflakeId>`
- **SockJS Fallback Upgrade:** `/ws-sockjs?ticket=<uuid>&destination=<ENUM>&targetId=<snowflakeId>` (CORS `allowedOriginPatterns = "*"`).

### 4.2 Supported `destination` Values & Authorization Mapping (`WebsocketDestination`)

| `destination` Param | Resolved STOMP / MQ Routing Key | `targetId` Required? | Security Check (`WebSocketSecurityService` -> `AccessGuard`) |
| :--- | :--- | :---: | :--- |
| `TEAM` | `/topic/team.{teamId}` | Yes | `accessGuard.requireTeamMember(userId, teamId)` (active team + `ACTIVE` membership; rejects `PENDING`/`DELETED` -> `403`) |
| `CHANNEL` | `/topic/channel.{channelId}` | Yes | `accessGuard.requireChannelAccess(userId, channelId, null, false)` (active channel + active team + `ACTIVE` membership) |
| `POST` | `/topic/post.{postId}` | Yes | `accessGuard.requirePostAccess(userId, postId, null, false)` (active post + active team + `ACTIVE` membership) |
| `PRIVATE_SESSION` | `/topic/session.{sessionId}` | Yes | `accessGuard.requireSessionParticipant(userId, sessionId)` (active session + participant) |
| `USER` | `/topic/user.{userId}` | Ignored *(uses `WS_USER_ID`)* | Defense-in-depth `accessGuard.requireActiveCaller(userId)` (active non-blocked user) |

### 4.3 Outbound Frame Payload (`SocketEvent<T>`) & AsyncAPI Contract
- Full AsyncAPI `3.0.0` event contract across all domain services: [Docs/asyncapi.yaml](../asyncapi.yaml).
- Every message pushed to subscribed clients wraps the domain payload DTO inside `SocketEvent`:
```json
{
  "eventType": "CREATE_MESSAGE",
  "timestamp": "2026-12-02T07:30:00.123456Z",
  "data": { "...domain-specific Payload DTO..." }
}
```

---

## 5. Defense-in-Depth Thresholds & Quotas

| Mechanism | Component | Exact Configured Value | Behavior on Violation |
| :--- | :--- | :--- | :--- |
| **Ticket TTL & Replay** | `WsTicketController` + `WsTicketHandshakeInterceptor` | `RedisKey.WS_TICKET` (`30s` TTL), atomic `GETDEL` | `401 Unauthorized` before upgrade |
| **Max Inbound Frame Size** | `WebSocketConfig` | `4 * 1024` bytes (`4 KB`) | Transport closes connection |
| **Slow Consumer Send Buffer** | `WebSocketConfig` | `512 * 1024` bytes (`512 KB`) | Transport drops slow consumer |
| **Slow Consumer Send Timeout** | `WebSocketConfig` | `10_000 ms` (`10s`) | Transport closes connection |
| **Idle Zombie Timeout** | `WebSocketConfig` | `15_000 ms` (`15s` `timeToFirstMessage`) | Closes socket if no `CONNECT` after upgrade |
| **Symmetric STOMP Heartbeat** | `WebSocketConfig` | `[15_000L, 15_000L]` (`ThreadPoolTaskScheduler` pool `2`) | Detects dead TCP peers symmetrically |
| **Inbound Command Whitelist** | `WebSocketBindingInterceptor` | `CONNECT`, `STOMP`, `SUBSCRIBE`, `UNSUBSCRIBE`, `DISCONNECT` | `MessageDeliveryException` -> STOMP `ERROR` + close |
| **Lock-Free GCRA Rate Limit** | `WebSocketBindingInterceptor` | `FRAME_INTERVAL_MS = 3_000 ms`, `MAX_BURST_MS = 18_000 ms` (`6` frames, covers frames & heartbeats) | `MessageDeliveryException("Too many frames")` -> STOMP `ERROR` + close |

---

## 6. Known Caveats & Operational Notes

1. **Multi-Node Sticky Handshake Behind APISIX / Cloudflare:** SockJS polling uses session state and `/ws` uses single-connection binding, so APISIX Route 2 uses `type: chash` on `remote_addr` (`apisix.yaml`). Behind `cloudflared`, `remote_addr` reflects the tunnel container IP when running `peacock-app > 1` node — acceptable while running 1 node or native WebSocket single-upgrade `/ws` directly.
2. **Soft-Deleted Resource, `PENDING` Member & Ghost-User Protection:** `WebSocketSecurityService` delegates all authorization checks to `AccessGuard` (mapping any `AppException` to `false` -> HTTP `403 Forbidden`), rejecting `DELETED` teams/channels/posts/sessions, `PENDING` or `DELETED` team memberships, and blocked or unknown users on `USER` handshakes.
3. **One Destination Per Connection Model:** Clients switching active channels/posts either open a new `/ws` connection per active view/ticket or maintain separate connections for `/topic/team.{id}`, `/topic/channel.{id}`, and `/topic/user.{id}`.
4. **Java 21 Virtual-Thread Compatibility:** Inbound rate limiting uses per-session `AtomicLong` CAS updates inside `sessionAttributes` (`ConcurrentHashMap` for `activeBindings` / `subscriptionCounts`) with zero blocking monitors that could pin carrier threads.
