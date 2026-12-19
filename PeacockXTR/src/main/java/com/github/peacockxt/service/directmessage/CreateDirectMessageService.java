package com.github.peacockxt.service.directmessage;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.PrivateMessagePayload;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.DirectMessageRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheDirectMessage;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.DirectMessage;
import com.github.peacockxt.models.PrivateSession;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.DirectMessageRepository;
import com.github.peacockxt.repository.implementation.PrivateSessionRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import com.github.peacockxt.service.provider.DirectMessageProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class CreateDirectMessageService {

    private final AccessGuard accessGuard;
    private final DirectMessageRedisDao directMessageRedisDao;
    private final DirectMessageRepository directMessageRepository;
    private final PrivateSessionRepository privateSessionRepository;
    private final DirectMessageProvider directMessageProvider;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void createDirectMessage(Long senderId, String content, Long replyToId, Long privateSessionId) {
        accessGuard.requireSessionParticipant(senderId, privateSessionId);

        if (replyToId != null) {
            CacheDirectMessage replyTarget = directMessageProvider.findById(replyToId)
                    .orElseThrow(() -> AppException.notFound("Replied message not found"));
            if (!privateSessionId.equals(replyTarget.getSessionId())) {
                throw AppException.notFound("Cannot reply to a message from another session");
            }
            if (EntityStatus.DELETED.matches(replyTarget.getStatus())) {
                throw AppException.conflict("Cannot reply to a deleted message");
            }
        }

        DirectMessage directMessage = directMessageBuilder(senderId, content, replyToId, privateSessionId);
        directMessageRepository.save(directMessage);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(directMessage, privateSessionId));

        CacheDirectMessage cacheDirectMessage = DirectMessageProvider.toCacheDirectMessage(directMessage);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                directMessageRedisDao.saveMessage(privateSessionId, cacheDirectMessage);
            }
        });
    }

    private DirectMessage directMessageBuilder(Long senderId, String content, Long replyToId, Long privateSessionId) {
        PrivateSession sessionRef = privateSessionRepository.getReferenceById(privateSessionId);
        LocalDateTime now = LocalDateTime.now();
        return DirectMessage.builder()
                .messageId(snowflakeIdGenerator.nextId())
                .senderId(senderId)
                .content(content)
                .status(EntityStatus.DEFAULT.getValue())
                .createAt(now)
                .sendAt(now)
                .updatedAt(now)
                .replyToId(replyToId)
                .privateSession(sessionRef)
                .sessionId(privateSessionId)
                .build();
    }

    private InternalEvent<PrivateMessagePayload> internalEventBuilder(DirectMessage directMessage, Long privateSessionId) {
        PrivateMessagePayload privateMessagePayload = PrivateMessagePayload.builder()
                .messageId(directMessage.getMessageId())
                .senderId(directMessage.getSenderId())
                .content(directMessage.getContent())
                .status(EntityStatus.DEFAULT.getValue())
                .createAt(directMessage.getCreateAt())
                .sendAt(directMessage.getSendAt())
                .updatedAt(directMessage.getUpdatedAt())
                .replyToId(directMessage.getReplyToId())
                .build();
        return InternalEvent.<PrivateMessagePayload>builder()
                .eventType(RealtimeEvent.CREATE_PRIVATE_MESSAGE.getEventName())
                .payload(privateMessagePayload)
                .destination(WebsocketDestination.PRIVATE_SESSION.getDestination(privateSessionId))
                .build();
    }
}
