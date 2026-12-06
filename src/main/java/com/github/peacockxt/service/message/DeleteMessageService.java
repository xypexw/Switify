package com.github.peacockxt.service.message;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.MessagePayload;
import com.github.peacockxt.infrastructure.cache.MessageRedisDao;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Message;
import com.github.peacockxt.policy.MessagePolicy;
import com.github.peacockxt.repository.implementation.MessageRepository;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@AllArgsConstructor
@Slf4j
public class DeleteMessageService {

    private static final String STATUS_DELETED = "DELETED";
    private static final String DELETED_CONTENT = "Message has been deleted";
    private static final String EVENT_NAME = "DELETE_MESSAGE";
    private final MessageRepository messageRepository;
    private final MessageRedisDao messageRedisDao;
    private final MessagePolicy messagePolicy;

    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void deleteMessage(Long channelId, Long messageId, Long userId, Long membershipId) {
        Message message = messageRepository.getMessagesByMessageId(messageId);
        messagePolicy.validateCanDeleteMessage(channelId, message, userId, membershipId);

        message.setStatus(STATUS_DELETED);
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
                .eventType(EVENT_NAME)
                .payload(payload)
                .destination(WebsocketDestination.CHANNEL.getDestination(channelId))
                .build();
    }
}
