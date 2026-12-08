package com.github.peacockxt.filter.websocket;

import com.github.peacockxt.infrastructure.constants.RedisKey;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Handshake interceptor that authenticates and authorizes WebSocket connections during the HTTP Upgrade phase.
 *
 * <ul>
 *   <li><b>Fail-Fast Validation:</b> Validates query parameters ({@code ticket}, {@code destination}, {@code targetId})
 *       before querying Redis to avoid consuming valid tickets on malformed requests.</li>
 *   <li><b>Single-Use Atomic Ticket ({@code GETDEL}):</b> Reads and deletes the ticket atomically in one Redis round-trip,
 *       preventing replay attacks and concurrent race conditions.</li>
 *   <li><b>Resource-Level Authorization:</b> Verifies fine-grained access to the target resource via {@link WebSocketSecurityService}.</li>
 *   <li><b>Session Context Seeding:</b> Injects {@code userId}, the single permitted {@code allowedDestination}, and a GCRA {@link AtomicLong}
 *       into {@code attributes} for downstream use by {@link WebSocketBindingInterceptor}.</li>
 * </ul>
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class WsTicketHandshakeInterceptor implements HandshakeInterceptor {

    /** Session attribute key storing the authenticated user's ID inside {@code WebSocketSession}. */
    public static final String ATTR_USER_ID = "WS_USER_ID";

    /** Session attribute key storing the single STOMP destination permitted for this connection. */
    public static final String ATTR_DESTINATION = "WS_DESTINATION";

    /** Session attribute key storing the next allowed timestamp (GCRA state) for lock-free rate limiting. */
    public static final String ATTR_RATE_LIMIT = "WS_RATE_LIMIT";

    private final StringRedisTemplate redisTemplate;
    private final WebSocketSecurityService securityService;

    /**
     * Executes the 4-step verification pipeline before upgrading the HTTP request to WebSocket:
     * <ol>
     *   <li>Validate query parameter syntax.</li>
     *   <li>Consume the single-use ticket atomically using Redis {@code GETDEL}.</li>
     *   <li>Authorize access to the target resource ({@code RBAC/ABAC}).</li>
     *   <li>Seed session attributes for the downstream STOMP channel interceptor.</li>
     * </ol>
     *
     * @return {@code true} if handshake succeeds and upgrade proceeds; {@code false} if rejected
     */
    @Override
    public boolean beforeHandshake(
            @NotNull ServerHttpRequest request,
            @NotNull ServerHttpResponse response,
            @NotNull WebSocketHandler wsHandler,
            @NotNull Map<String, Object> attributes
    ) {
        MultiValueMap<String, String> params = UriComponentsBuilder.fromUri(request.getURI())
                .build()
                .getQueryParams();

        // 1. Validate query parameters before consuming the ticket
        String ticket = params.getFirst("ticket");
        if (!StringUtils.hasText(ticket)) {
            return reject(response, HttpStatus.UNAUTHORIZED, "Missing ticket");
        }

        WebsocketDestination destType = parseDestination(params.getFirst("destination"));
        if (destType == null) {
            return reject(response, HttpStatus.BAD_REQUEST, "Invalid destination");
        }

        Long targetId = null;
        if (destType != WebsocketDestination.USER) {
            targetId = parseLong(params.getFirst("targetId"));
            if (targetId == null) {
                return reject(response, HttpStatus.BAD_REQUEST, "Invalid or missing targetId");
            }
        }

        // 2. Fetch userId and delete ticket atomically (GETDEL)
        String userIdRaw = redisTemplate.opsForValue().getAndDelete(RedisKey.WS_TICKET.build(ticket));
        Long userId = parseLong(userIdRaw);
        if (userId == null) {
            return reject(response, HttpStatus.UNAUTHORIZED, "Invalid or expired ticket");
        }

        // 3. Enforce resource-level access control
        if (!isAuthorized(destType, userId, targetId)) {
            return reject(response, HttpStatus.FORBIDDEN,
                    "userId=" + userId + " cannot access " + destType + ":" + targetId);
        }

        // 4. Bind the single permitted STOMP destination to this WebSocket session
        Long resolvedId = (destType == WebsocketDestination.USER) ? userId : targetId;
        String allowedDestination = destType.getDestination(resolvedId);

        attributes.put(ATTR_USER_ID, userId);
        attributes.put(ATTR_DESTINATION, allowedDestination);
        attributes.put(ATTR_RATE_LIMIT, new AtomicLong(0));

        log.debug("WS handshake accepted [userId={}, destination={}]", userId, allowedDestination);
        return true;
    }

    /**
     * Post-handshake hook (no-op because full session context is seeded in {@link #beforeHandshake}).
     */
    @Override
    public void afterHandshake(
            @NotNull ServerHttpRequest request,
            @NotNull ServerHttpResponse response,
            @NotNull WebSocketHandler wsHandler,
            Exception exception
    ) {
    }

    /**
     * Dispatches resource authorization for {@code userId} and {@code targetId} based on {@link WebsocketDestination}.
     */
    private boolean isAuthorized(WebsocketDestination type, Long userId, Long targetId) {
        return switch (type) {
            case TEAM -> securityService.teamAuthorized(userId, targetId);
            case CHANNEL -> securityService.channelAuthorized(userId, targetId);
            case POST -> securityService.postAuthorized(userId, targetId);
            case PRIVATE_SESSION -> securityService.privateSessionAuthorized(userId, targetId);
            // Verify the user exists via WebSocketSecurityService rather than allowing USER unconditionally
            case USER -> securityService.userAuthorized(userId);
        };
    }

    /**
     * Logs the rejection reason, sets the HTTP error status code, and returns {@code false} to abort the upgrade.
     */
    private boolean reject(ServerHttpResponse response, HttpStatus status, String reason) {
        log.warn("WS handshake rejected ({}): {}", status.value(), reason);
        response.setStatusCode(status);
        return false;
    }

    /**
     * Maps the raw {@code destination} string to {@link WebsocketDestination} (case-insensitive);
     * returns {@code null} if blank or unknown.
     */
    private WebsocketDestination parseDestination(String raw) {
        if (!StringUtils.hasText(raw)) return null;
        try {
            return WebsocketDestination.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Safely parses a string into a {@link Long}, returning {@code null} instead of throwing on blank or invalid input.
     */
    private Long parseLong(String raw) {
        if (!StringUtils.hasText(raw)) return null;
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
