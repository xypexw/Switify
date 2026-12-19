package com.github.peacockxt.service.message;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.MessagePayload;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.MessageRedisDao;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Message;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.MessageRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Objects;

@Service
@RequiredArgsConstructor
@Slf4j
public class DeleteMessageService {

    private static final String DELETED_CONTENT = "Message has been deleted";

    private final MessageRepository messageRepository;
    private final MessageRedisDao messageRedisDao;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void deleteMessage(Long channelId, Long messageId, Long userId) {
        accessGuard.requireChannelAccess(userId, channelId, null, false);

        Message message = messageRepository.getMessagesByMessageId(messageId);
        if (message == null || !Objects.equals(channelId, message.getChannelId())) {
            throw AppException.notFound("Message not found in this channel");
        }
        if (!Objects.equals(userId, message.getSenderId())) {
            throw AppException.forbidden("Only the sender can delete this message");
        }
        if (EntityStatus.DELETED.matches(message.getStatus())) {
            throw AppException.conflict("Message is already deleted");
        }

        message.setStatus(EntityStatus.DELETED.getValue());
        message.setUpdateAt(LocalDateTime.now());
        message.setContent(DELETED_CONTENT);

        messageRepository.save(message);
        log.debug("Message persisted to DB as deleted: messageId={}", message.getMessageId());

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(message, channelId));

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                messageRedisDao.deleteMessageData(message.getMessageId());
            }
        });
    }

    private InternalEvent<MessagePayload> internalEventBuilder(Message message, Long channelId) {
        MessagePayload payload = MessagePayload.builder()
                .messageId(message.getMessageId())
                .channelId(channelId)
                .status(message.getStatus())
                .content(message.getContent())
                .build();

        return InternalEvent.<MessagePayload>builder()
                .eventType(RealtimeEvent.DELETE_MESSAGE.getEventName())
                .payload(payload)
                .destination(WebsocketDestination.CHANNEL.getDestination(channelId))
                .build();
    }
}
