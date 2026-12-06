package com.github.peacockxt.service.directmessage;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.PrivateMessagePayload;
import com.github.peacockxt.infrastructure.cache.DirectMessageRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CachePrivateSession;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.DirectMessage;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import com.github.peacockxt.repository.implementation.DirectMessageRepository;
import com.github.peacockxt.service.provider.PrivateSessionProvider;
import lombok.AllArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@AllArgsConstructor
@Service
public class DeleteDirectMessageService {
    private final DirectMessageRepository directMessageRepository;
    private final DirectMessageRedisDao directMessageRedisDao;
    private final PrivateSessionProvider privateSessionProvider;
    private final String DELETED_STATUS = "DELETED";
    private final String event_name = "DELETED_PRIVATE_MESSAGE";
    private final String DELETED_CONTENT = "Message have been deleted";
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void deletedDirectMessage(Long directMessageId, Long privateSessionId, Long currentUserId) {
        CachePrivateSession privateSession = privateSessionProvider.getPrivateSession(privateSessionId);
        if (privateSession == null) {
            throw new BusinessLogicException("session not found");
        }

        boolean isParticipant = currentUserId.equals(privateSession.getConnectorId())
                || currentUserId.equals(privateSession.getReceiverId());
        if (!isParticipant) {
            throw new BusinessLogicException("user do not belong to this session");
        }

        DirectMessage message = directMessageRepository.getDirectMessageByMessageId(directMessageId);
        if (message == null) {
            throw new BusinessLogicException("message not found");
        }

        // [FIX BUG 4 - Cross-session IDOR] Chặn dùng session 1 trên URL để xóa tin nhắn thuộc session 2.
        if (!privateSessionId.equals(message.getSessionId())) {
            throw new BusinessLogicException("Message does not belong to this session");
        }

        // [FIX BUG 4 - Ownership] Chỉ người gửi mới có quyền xóa tin nhắn của chính mình trong DM.
        if (!currentUserId.equals(message.getSenderId())) {
            throw new BusinessLogicException("Only the sender can delete this message");
        }

        // Tránh xóa lặp và bắn event thừa lên RabbitMQ.
        if (DELETED_STATUS.equals(message.getStatus())) {
            throw new BusinessLogicException("Message is already deleted");
        }

        message.setStatus(DELETED_STATUS);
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
                .status(DELETED_STATUS)
                .build();
        return InternalEvent.<PrivateMessagePayload>builder()
                .eventType(event_name)
                .payload(payload)
                .destination(WebsocketDestination.PRIVATE_SESSION.getDestination(privateSessionId))
                .build();
    }
}
