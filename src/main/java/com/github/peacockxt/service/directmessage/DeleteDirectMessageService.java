package com.github.peacockxt.service.directmessage;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.PrivateMessagePayload;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.DirectMessageRedisDao;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.DirectMessage;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.DirectMessageRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@RequiredArgsConstructor
@Service
public class DeleteDirectMessageService {

    private static final String DELETED_CONTENT = "Message have been deleted";

    private final DirectMessageRepository directMessageRepository;
    private final DirectMessageRedisDao directMessageRedisDao;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void deletedDirectMessage(Long directMessageId, Long privateSessionId, Long currentUserId) {
        accessGuard.requireSessionParticipant(currentUserId, privateSessionId);

        DirectMessage message = directMessageRepository.getDirectMessageByMessageId(directMessageId);
        if (message == null || !privateSessionId.equals(message.getSessionId())) {
            throw AppException.notFound("Message not found in this session");
        }
        if (!currentUserId.equals(message.getSenderId())) {
            throw AppException.forbidden("Only the sender can delete this message");
        }
        if (EntityStatus.DELETED.matches(message.getStatus())) {
            throw AppException.conflict("Message is already deleted");
        }

        message.setStatus(EntityStatus.DELETED.getValue());
        message.setContent(DELETED_CONTENT);
        message.setUpdatedAt(LocalDateTime.now());

        directMessageRepository.save(message);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(message, privateSessionId));

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                directMessageRedisDao.deleteMessageData(directMessageId);
            }
        });
    }

    InternalEvent<PrivateMessagePayload> internalEventBuilder(DirectMessage directMessage, Long privateSessionId) {
        PrivateMessagePayload payload = PrivateMessagePayload.builder()
                .messageId(directMessage.getMessageId())
                .content(directMessage.getContent())
                .updatedAt(directMessage.getUpdatedAt())
                .status(EntityStatus.DELETED.getValue())
                .build();
        return InternalEvent.<PrivateMessagePayload>builder()
                .eventType(RealtimeEvent.DELETED_PRIVATE_MESSAGE.getEventName())
                .payload(payload)
                .destination(WebsocketDestination.PRIVATE_SESSION.getDestination(privateSessionId))
                .build();
    }
}
