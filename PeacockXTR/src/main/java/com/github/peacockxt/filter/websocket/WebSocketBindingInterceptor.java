package com.github.peacockxt.filter.websocket;

import com.github.peacockxt.infrastructure.messagequeue.DynamicBindingInstaller;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.context.event.EventListener;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.SimpMessageType;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.messaging.SessionDisconnectEvent;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Channel interceptor guarding inbound STOMP traffic on the read-only WebSocket pipeline.
 *
 * <ul>
 *   <li><b>Command Whitelisting:</b> Allows only connection lifecycle frames; blocks {@code SEND}, {@code ACK}, transactions, etc.</li>
 *   <li><b>Lock-Free GCRA Rate Limiting:</b> Enforces frame and heartbeat limits (1 frame/3s, max burst 6 frames) via an {@link AtomicLong}
 *       stored in {@code sessionAttributes} — lock-free, Java 21 virtual-thread friendly, and automatically GC'd on disconnect.</li>
 *   <li><b>Dynamic MQ Binding:</b> Verifies the subscription destination against the handshake ticket and binds/unbinds the RabbitMQ routing key.</li>
 * </ul>
 *
 * <p>Any violation throws {@link MessageDeliveryException}, causing {@code StompSubProtocolHandler}
 * to emit an {@code ERROR} frame and terminate the connection immediately.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class WebSocketBindingInterceptor implements ChannelInterceptor {

    private static final Set<StompCommand> ALLOWED_COMMANDS = EnumSet.of(
            StompCommand.CONNECT,
            StompCommand.STOMP,
            StompCommand.SUBSCRIBE,
            StompCommand.UNSUBSCRIBE,
            StompCommand.DISCONNECT
    );

    /** Baseline emission interval: average 1 frame per 3 seconds. */
    private static final long FRAME_INTERVAL_MS = 3_000L;

    /** Burst tolerance threshold: up to 6 consecutive frames (covers CONNECT + SUBSCRIBE + network jitter). */
    private static final long MAX_BURST_MS = FRAME_INTERVAL_MS * 6;

    private final DynamicBindingInstaller dynamicBindingInstaller;
    private final ConcurrentHashMap<String, String> activeBindings = new ConcurrentHashMap<>();

    /**
     * Filters and dispatches every inbound message before it enters {@code clientInboundChannel}.
     *
     * <ol>
     *   <li>Allows {@code DISCONNECT} unconditionally so session cleanup runs safely.</li>
     *   <li>Applies rate limiting to {@link SimpMessageType#HEARTBEAT} (including {@code \n} payloads normalized by {@code StompDecoder}).</li>
     *   <li>Validates commands against {@link #ALLOWED_COMMANDS}, enforces rate limits, and triggers {@code SUBSCRIBE}/{@code UNSUBSCRIBE} hooks.</li>
     * </ol>
     *
     * @throws MessageDeliveryException if a command is forbidden or exceeds the allowed rate threshold
     */
    @Override
    public Message<?> preSend(@NotNull Message<?> message, @NotNull MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null) {
            return message;
        }

        SimpMessageType messageType = accessor.getMessageType();
        StompCommand command = accessor.getCommand();

        // Always allow DISCONNECT (client-initiated or Spring internal) so resources can be cleaned up safely
        if (messageType == SimpMessageType.DISCONNECT || command == StompCommand.DISCONNECT) {
            return message;
        }

        // 1. Mitigate heartbeat floods (both text and binary "\n" frames map to SimpMessageType.HEARTBEAT via StompDecoder)
        if (messageType == SimpMessageType.HEARTBEAT) {
            enforceRateLimit(accessor);
            return message;
        }

        // Ignore internal Spring messages that do not carry a STOMP command
        if (command == null) {
            return message;
        }

        // 2. Reject disallowed STOMP commands and rate-limit control frames
        if (!ALLOWED_COMMANDS.contains(command)) {
            log.warn("Disallowed STOMP command {} [session={}]", command, accessor.getSessionId());
            throw new MessageDeliveryException("Read-only WebSocket: command not allowed");
        }
        enforceRateLimit(accessor);

        switch (command) {
            case SUBSCRIBE -> handleSubscribe(accessor);
            case UNSUBSCRIBE -> unbind(accessor.getSessionId());
            default -> {}
        }
        return message;
    }

    /**
     * Executes lock-free GCRA (Generic Cell Rate Algorithm) using a CAS loop on {@link AtomicLong}.
     *
     * <p>Maintains a sustained rate of 1 frame per {@code FRAME_INTERVAL_MS} while absorbing bursts up to 6 frames;
     * exceeding the burst budget rejects the frame and closes the session.
     *
     * @throws MessageDeliveryException when an inbound frame or heartbeat flood is detected
     */
    private void enforceRateLimit(StompHeaderAccessor accessor) {
        Map<String, Object> attrs = accessor.getSessionAttributes();
        if (attrs == null || !(attrs.get(WsTicketHandshakeInterceptor.ATTR_RATE_LIMIT) instanceof AtomicLong nextAllowed)) {
            return;
        }

        long now = System.currentTimeMillis();
        while (true) {
            long current = nextAllowed.get();
            long updated = Math.max(now, current) + FRAME_INTERVAL_MS;
            if (updated - now > MAX_BURST_MS) {
                log.warn("Inbound frame/heartbeat flood detected [session={}]", accessor.getSessionId());
                throw new MessageDeliveryException("Too many frames");
            }
            if (nextAllowed.compareAndSet(current, updated)) {
                return;
            }
        }
    }

    /**
     * Verifies {@code destination} against the handshake session metadata and installs a dynamic RabbitMQ binding.
     *
     * <p>Idempotent per {@code sessionId} and automatically rolls back the local tracking entry if broker binding fails.
     *
     * @throws MessageDeliveryException if {@code destination} is invalid or does not match the ticket's bound destination
     */
    private void handleSubscribe(StompHeaderAccessor accessor) {
        String sessionId = accessor.getSessionId();
        String destination = accessor.getDestination();
        Map<String, Object> attrs = accessor.getSessionAttributes();

        String allowedDestination = attrs != null
                ? (String) attrs.get(WsTicketHandshakeInterceptor.ATTR_DESTINATION)
                : null;

        if (sessionId == null || allowedDestination == null || !allowedDestination.equals(destination)) {
            log.warn("Unauthorized SUBSCRIBE [session={}, expected={}, actual={}]",
                    sessionId, allowedDestination, destination);
            throw new MessageDeliveryException("Unauthorized destination");
        }

        if (activeBindings.putIfAbsent(sessionId, destination) == null) {
            try {
                dynamicBindingInstaller.subscribeToRoutingKey(destination);
            } catch (Exception e) {
                activeBindings.remove(sessionId, destination);
                throw e;
            }
        }
    }

    /**
     * Listens for Spring WebSocket disconnect events to reclaim any active broker binding for the closed session.
     */
    @EventListener
    public void onDisconnect(SessionDisconnectEvent event) {
        unbind(event.getSessionId());
    }

    /**
     * Removes the session mapping from {@link #activeBindings} and decrements the dynamic RabbitMQ routing-key binding.
     */
    private void unbind(String sessionId) {
        if (sessionId == null) return;
        String destination = activeBindings.remove(sessionId);
        if (destination != null) {
            dynamicBindingInstaller.unsubscribeFromRoutingKey(destination);
        }
    }
}
