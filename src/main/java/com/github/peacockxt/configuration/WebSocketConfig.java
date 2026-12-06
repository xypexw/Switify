package com.github.peacockxt.configuration;

import com.github.peacockxt.filter.websocket.WebSocketBindingInterceptor;
import com.github.peacockxt.filter.websocket.WsTicketHandshakeInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketTransportRegistration;

/**
 * Configures STOMP over WebSocket infrastructure using a read-only server-push model with multi-layer defense.
 *
 * <ul>
 *   <li><b>Handshake Gatekeeping:</b> Exposes {@code /ws} (native) and {@code /ws-sockjs} (fallback),
 *       authenticated during the HTTP upgrade via {@link WsTicketHandshakeInterceptor}.</li>
 *   <li><b>Heartbeat &amp; Simple Broker:</b> Enables the in-memory broker for {@code /topic} and {@code /queue}
 *       with symmetric 15s heartbeats running on a dedicated scheduler.</li>
 *   <li><b>Transport Hardening:</b> Caps inbound frames at 4KB, enforces a 512KB send buffer backpressure limit
 *       and send timeouts to isolate slow consumers and zombie connections.</li>
 *   <li><b>Inbound Pipeline:</b> Registers {@link WebSocketBindingInterceptor} for command whitelisting,
 *       GCRA rate limiting, and dynamic MQ binding orchestration.</li>
 * </ul>
 */
@Configuration
@EnableWebSocketMessageBroker
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    /** Default heartbeat interval (15 seconds) synchronized between the STOMP broker and SockJS transport. */
    private static final long HEARTBEAT_INTERVAL_MS = 15_000L;

    private final WebSocketBindingInterceptor webSocketBindingInterceptor;
    private final WsTicketHandshakeInterceptor wsTicketHandshakeInterceptor;

    /**
     * Initializes an isolated {@link TaskScheduler} dedicated to periodic STOMP broker heartbeat ping/pong tasks.
     */
    @Bean(name = "wsHeartbeatTaskScheduler")
    public TaskScheduler wsHeartbeatTaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("ws-heartbeat-");
        scheduler.initialize();
        return scheduler;
    }

    /**
     * Registers STOMP handshake endpoints and attaches {@link WsTicketHandshakeInterceptor} to validate single-use tickets.
     */
    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        registry.addEndpoint("/ws")
                .addInterceptors(wsTicketHandshakeInterceptor)
                .setAllowedOriginPatterns("*");

        // Keep if the frontend still uses SockJS; remove this block if only native WebSocket is required
        registry.addEndpoint("/ws-sockjs")
                .addInterceptors(wsTicketHandshakeInterceptor)
                .setAllowedOriginPatterns("*")
                .withSockJS()
                .setHeartbeatTime(HEARTBEAT_INTERVAL_MS);
    }

    /**
     * Configures the in-memory message broker for {@code /topic} and {@code /queue} destination prefixes
     * with bidirectional heartbeat intervals.
     */
    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.enableSimpleBroker("/topic", "/queue")
                .setHeartbeatValue(new long[]{HEARTBEAT_INTERVAL_MS, HEARTBEAT_INTERVAL_MS})
                .setTaskScheduler(wsHeartbeatTaskScheduler());
    }

    /**
     * Configures WebSocket transport protection thresholds:
     * limits inbound frames to 4KB, drops slow consumers exceeding the 512KB send buffer or 10s send time limit,
     * and closes idle connections that fail to send a {@code CONNECT} frame within 15s after handshake.
     */
    @Override
    public void configureWebSocketTransport(WebSocketTransportRegistration registry) {
        registry.setMessageSizeLimit(4 * 1024)        // Client only sends CONNECT/SUBSCRIBE, so 4KB is ample
                .setSendBufferSizeLimit(512 * 1024)   // Disconnect slow clients if send buffer exceeds 512KB
                .setSendTimeLimit(10_000)             // Close connection if frame write exceeds 10 seconds
                .setTimeToFirstMessage(15_000);       // Close connection if CONNECT is not sent within 15s after handshake
    }

    /**
     * Registers {@link WebSocketBindingInterceptor} on {@code clientInboundChannel}
     * to validate and rate-limit every inbound STOMP frame before it reaches the broker.
     */
    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(webSocketBindingInterceptor);
    }
}
