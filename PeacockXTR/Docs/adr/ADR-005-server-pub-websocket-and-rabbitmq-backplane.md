# ADR-005: Server-Pub WebSocket Architecture & RabbitMQ Backplane

- **Status:** Accepted *(WebSocket handshake, GCRA rate limiting, and inbound pipeline implemented — see [websocket/README.md](../websocket/README.md))*
- **Date:** 2026-12-02
- **Components:** `configuration/RabbitMQDirectConfig.java`, `configuration/WebSocketConfig.java`, `controller/WsTicketController.java`, `filter/websocket/WsTicketHandshakeInterceptor.java`, `filter/websocket/WebSocketBindingInterceptor.java`, `filter/websocket/WebSocketSecurityService.java`, `infrastructure/constants/WebsocketDestination.java`, `infrastructure/messagequeue/LocalEventDispatcher.java`, `infrastructure/messagequeue/DynamicBindingInstaller.java`, `infrastructure/messagequeue/DirectMessageListener.java`, `dto/event/InternalEvent.java`, `dto/event/SocketEvent.java`

---

## Context

PeacockXTR runs horizontally across multiple stateless application nodes. Clients maintain persistent WebSocket/STOMP connections to whichever node they landed on, while REST write mutations can hit **any** node. Furthermore, letting clients publish directly to WebSocket topics creates split-brain validation and bypasses MySQL transactions and idempotency checks.

## Decision

### 1. Server-Pub Only Across All Domains
- Clients **never** mutate application state over WebSocket frames.
- Every state change enters through a REST controller -> `@Transactional` domain service -> MySQL commit -> `LocalEventDispatcher.dispatchToRabbitMQ(InternalEvent)` -> RabbitMQ -> WebSocket push.

### 2. RabbitMQ Direct Exchange Backplane (`RabbitMQDirectConfig`)
- **Exchange:** `DirectExchange("the.direct.exchange")` (`RabbitMQDirectConfig.DIRECT_EXCHANGE_NAME`).
- **Node Queue:** Each application instance declares its own ephemeral `AnonymousQueue()` (`nodeQueue`), auto-deleted when the node disconnects.
- **Serialization:** `Jackson2JsonMessageConverter` backed by the global `ObjectMapper`.
- **Dynamic Subscription Routing (`DynamicBindingInstaller`):**
  - Maintains a thread-safe per-node reference count `ConcurrentHashMap<String, Integer> subscriptionCounts` keyed by `routingKey` (identical to the STOMP destination string).
  - `subscribeToRoutingKey(routingKey)`: When count transitions `0 -> 1`, calls `amqpAdmin.declareBinding(bind(nodeQueue).to(directExchange).with(routingKey))`.
  - `unsubscribeFromRoutingKey(routingKey)`: When count transitions `1 -> 0`, calls `amqpAdmin.removeBinding(...)`.
  - This ensures a node **only** receives RabbitMQ messages for topics that have at least one active local WebSocket subscriber.

### 3. Topic / Routing Key Topology (`WebsocketDestination`)

| Enum Constant | Pattern (STOMP Destination & RabbitMQ Routing Key) | Domain Events Routed Here |
| :--- | :--- | :--- |
| `TEAM` | `/topic/team.%s` | `CREATE_TEAM`, `UPDATE_TEAM`, `DELETE_TEAM`, `CREATE_CHANNEL`, `UPDATE_CHANNEL`, `DELETE_CHANNEL`, `CREATE_POST`, `UPDATE_POST`, `DELETE_POST`, `CREATE_EVENT`, `DELETE_EVENT`, `CREATE_EMOJI`, `DELETE_EMOJI` |
| `CHANNEL` | `/topic/channel.%s` | `CREATE_MESSAGE`, `UPDATE_MESSAGE`, `DELETE_MESSAGE` |
| `POST` | `/topic/post.%s` | `CREATE_COMMENT`, `UPDATE_COMMENT`, `DELETE_COMMENT` |
| `PRIVATE_SESSION` | `/topic/session.%s` | `CREATE_PRIVATE_MESSAGE`, `UPDATE_PRIVATE_MESSAGE`, `DELETED_PRIVATE_MESSAGE` |
| `USER` | `/topic/user.%s` | Reserved for personal user-level notifications (invites, kicks, etc.) |

### 4. End-to-End Event Envelope Pipeline

```mermaid
sequenceDiagram
    participant Service as Domain Write Service (Node A)
    participant DB as MySQL
    participant Disp as LocalEventDispatcher (Node A)
    participant RMQ as RabbitMQ (the.direct.exchange)
    participant List as DirectMessageListener (Node B)
    participant WS as SimpMessagingTemplate (Node B)

    Service->>DB: Persist entity inside @Transactional
    Service->>Disp: dispatchToRabbitMQ(InternalEvent{eventType, payload, destination})
    Note over DB,Disp: Deferred via TransactionSynchronization.afterCommit()
    DB-->>Service: COMMIT OK
    Disp->>RMQ: convertAndSend("the.direct.exchange", destination, InternalEvent)
    RMQ-->>List: Deliver to Node B's nodeQueue (if dynamically bound)
    List->>WS: convertAndSend(destination, SocketEvent{eventType, timestamp, data})
```

- **Internal Envelope (`InternalEvent<T>`):** `{ eventType, payload, destination }`
- **Client Wire Envelope (`SocketEvent<T>`):** `{ eventType, timestamp (Instant.now()), data }`

## Invariants

- `LocalEventDispatcher.dispatchToRabbitMQ()` **must** check `TransactionSynchronizationManager.isSynchronizationActive()` and defer `rabbitTemplate.convertAndSend(...)` to `afterCommit()`. If a MySQL transaction rolls back, zero events are emitted.
- Routing keys published to RabbitMQ must strictly match `WebsocketDestination.getDestination(id)` so dynamic bindings match 1:1.

## Consequences

- **Pros:** Horizontal multi-node fan-out with zero cross-node broadcast waste (only subscribed topics bind), clean decoupling between REST write nodes and WebSocket delivery nodes, no phantom events on DB rollback.
- **Cons:** Best-effort at-most-once delivery after DB commit (no transactional outbox table yet if RabbitMQ is unreachable at `afterCommit()` time).
