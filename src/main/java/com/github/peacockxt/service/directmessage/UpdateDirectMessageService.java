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

@Service
@RequiredArgsConstructor
public class UpdateDirectMessageService {

    private final DirectMessageRepository directMessageRepository;
    private final DirectMessageRedisDao directMessageRedisDao;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void updatedDirectMessage(Long directMessageId, Long privateSessionId,
                                     Long currentUserId, String content) {
        accessGuard.requireSessionParticipant(currentUserId, privateSessionId);

        DirectMessage message = directMessageRepository.getDirectMessageByMessageId(directMessageId);
        if (message == null || !privateSessionId.equals(message.getSessionId())) {
            throw AppException.notFound("Message not found in this session");
        }
        if (!currentUserId.equals(message.getSenderId())) {
            throw AppException.forbidden("Only the sender can edit this message");
        }
        if (EntityStatus.DELETED.matches(message.getStatus())) {
            throw AppException.conflict("Cannot edit a deleted message");
        }

        message.setStatus(EntityStatus.EDITED.getValue());
        message.setContent(content);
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

    InternalEvent<PrivateMessagePayload> internalEventBuilder(DirectMessage message, Long privateSessionId) {
        PrivateMessagePayload payload = PrivateMessagePayload.builder()
                .messageId(message.getMessageId())
                .content(message.getContent())
                .status(message.getStatus())
                .updatedAt(message.getUpdatedAt())
                .build();
        return InternalEvent.<PrivateMessagePayload>builder()
                .eventType(RealtimeEvent.UPDATE_PRIVATE_MESSAGE.getEventName())
                .payload(payload)
                .destination(WebsocketDestination.PRIVATE_SESSION.getDestination(privateSessionId))
                .build();
    }
}
