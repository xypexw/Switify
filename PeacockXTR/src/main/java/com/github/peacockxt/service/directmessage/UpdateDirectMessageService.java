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

@Service
@AllArgsConstructor
public class UpdateDirectMessageService {

    private final DirectMessageRepository directMessageRepository;
    private final DirectMessageRedisDao directMessageRedisDao;
    private final PrivateSessionProvider privateSessionProvider;

    private final LocalEventDispatcher localEventDispatcher;

    private final String EDITED_STATUS = "EDITED";
    private final String DELETED_STATUS = "DELETED";
    private final String event_name = "UPDATE_PRIVATE_MESSAGE";

    @Transactional
    public void updatedDirectMessage(Long directMessageId, Long privateSessionId,
                                     Long currentUserId, String content) {
        // [FIX BUG 6 - mở rộng cho PUT] Không cho sửa nội dung thành null/blank.
        if (content == null || content.isBlank()) {
            throw new BusinessLogicException("Message content must not be blank");
        }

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

        // [FIX BUG 4 - Cross-session IDOR] Tin nhắn phải thuộc đúng sessionId trên URL path.
        if (!privateSessionId.equals(message.getSessionId())) {
            throw new BusinessLogicException("Message does not belong to this session");
        }

        // [FIX BUG 4 - Ownership] Chỉ người gửi ban đầu mới được sửa tin nhắn của mình (đối phương không được sửa).
        if (!currentUserId.equals(message.getSenderId())) {
            throw new BusinessLogicException("Only the sender can edit this message");
        }

        // [FIX BUG 5 - Tombstone resurrection] Cấm sửa tin nhắn đã bị xóa mềm.
        if (DELETED_STATUS.equals(message.getStatus())) {
            throw new BusinessLogicException("Cannot edit a deleted message");
        }
        message.setStatus(EDITED_STATUS);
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
                .eventType(event_name)
                .payload(payload)
                .destination(WebsocketDestination.PRIVATE_SESSION.getDestination(privateSessionId))
                .build();
    }
}
