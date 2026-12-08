package com.github.peacockxt.service.directmessage;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.PrivateMessagePayload;
import com.github.peacockxt.infrastructure.cache.DirectMessageRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheDirectMessage;
import com.github.peacockxt.infrastructure.cache.models.CachePrivateSession;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.DirectMessage;
import com.github.peacockxt.models.PrivateSession;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import com.github.peacockxt.repository.implementation.DirectMessageRepository;
import com.github.peacockxt.repository.implementation.PrivateSessionRepository;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import com.github.peacockxt.service.provider.DirectMessageProvider;
import com.github.peacockxt.service.provider.PrivateSessionProvider;
import com.github.peacockxt.service.provider.UserProvider;
import jakarta.transaction.Transactional;
import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@AllArgsConstructor
public class CreateDirectMessageService {
    private final UserProvider userProvider;
    private final DirectMessageRedisDao directMessageRedisDao;
    private final DirectMessageRepository directMessageRepository;
    private final PrivateSessionRepository privateSessionRepository;
    private final PrivateSessionProvider privateSessionProvider;
    private final DirectMessageProvider directMessageProvider;
    private final SnowflakeIdGenerator snowflakeIdGenerator;

    private LocalEventDispatcher localEventDispatcher;

    private final String DEFAULT_STATUS = "DEFAULT";
    private final String DELETED_STATUS = "DELETED";
    private final String event_name = "CREATE_PRIVATE_MESSAGE";

    @Transactional
    public void createDirectMessage(Long senderId, String content, Long replyToId, Long privateSessionId) {
        validateCreate(senderId, content, replyToId, privateSessionId);
        DirectMessage directMessage = directMessageBuilder(senderId, content, replyToId, privateSessionId);
        directMessageRepository.save(directMessage);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(directMessage, privateSessionId));

        CacheDirectMessage cacheDirectMessage = CacheDirectMessage.builder()
                .messageId(directMessage.getMessageId())
                .content(directMessage.getContent())
                .senderId(directMessage.getSenderId())
                .status(directMessage.getStatus())
                .updatedAt(directMessage.getUpdatedAt())
                .createAt(directMessage.getCreateAt())
                .sendAt(directMessage.getSendAt())
                .replyToId(directMessage.getReplyToId())
                .sessionId(privateSessionId)
                .build();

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
                .status(DEFAULT_STATUS)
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
                .status(DEFAULT_STATUS)
                .createAt(directMessage.getCreateAt())
                .sendAt(directMessage.getSendAt())
                .updatedAt(directMessage.getUpdatedAt())
                .replyToId(directMessage.getReplyToId())
                .build();
        return InternalEvent.<PrivateMessagePayload>builder()
                .eventType(event_name)
                .payload(privateMessagePayload)
                .destination(WebsocketDestination.PRIVATE_SESSION.getDestination(privateSessionId))
                .build();
    }

    private void validateCreate(Long senderId, String content, Long replyToId, Long privateSessionId) {
        // Reject null or blank content instead of persisting NULL to the database
        if (content == null || content.isBlank()) {
            throw new BusinessLogicException("Message content must not be blank");
        }

        if (!userProvider.hasUser(senderId)) {
            throw new BusinessLogicException("user does not exist");
        }

        CachePrivateSession privateSession = privateSessionProvider.getPrivateSession(privateSessionId);
        if (privateSession == null) {
            throw new BusinessLogicException("session does not exist");
        }

        // Only participants (connector or receiver) may send messages in this session
        boolean isParticipant = senderId.equals(privateSession.getConnectorId())
                || senderId.equals(privateSession.getReceiverId());
        if (!isParticipant) {
            throw new BusinessLogicException("User does not belong to this session");
        }

        // IDOR guard: when replyToId is provided, the target message must exist, belong to this session, and not be deleted
        if (replyToId != null) {
            CacheDirectMessage replyTarget = directMessageProvider.getMessage(replyToId);
            if (replyTarget == null) {
                throw new BusinessLogicException("Replied message not found");
            }
            if (!privateSessionId.equals(replyTarget.getSessionId())) {
                throw new BusinessLogicException("Cannot reply to a message from another session");
            }
            if (DELETED_STATUS.equals(replyTarget.getStatus())) {
                throw new BusinessLogicException("Cannot reply to a deleted message");
            }
        }
    }
}
