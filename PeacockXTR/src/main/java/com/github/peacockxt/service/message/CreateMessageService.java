package com.github.peacockxt.service.message;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.MessagePayload;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.MessageRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMessage;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Channel;
import com.github.peacockxt.models.Message;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.ChannelRepository;
import com.github.peacockxt.repository.implementation.MessageRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import com.github.peacockxt.service.provider.MessageProvider;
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
public class CreateMessageService {

    private final MessageRepository messageRepository;
    private final MessageRedisDao messageRedisDao;
    private final ChannelRepository channelRepository;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final AccessGuard accessGuard;
    private final MessageProvider messageProvider;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void createMessage(Long senderId, String content, Long replyId, Long channelId) {
        accessGuard.requireChannelAccess(senderId, channelId, null, true);

        if (replyId != null) {
            CacheMessage replyTarget = messageProvider.findById(replyId).orElse(null);
            if (replyTarget == null || !Objects.equals(channelId, replyTarget.getChannelId())) {
                throw AppException.notFound("Reply target message does not exist in this channel");
            }
        }

        Message message = messageBuilder(senderId, content, replyId, channelId);
        messageRepository.save(message);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(message, channelId));

        CacheMessage cacheMessage = MessageProvider.toCacheMessage(message);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                messageRedisDao.saveMessage(channelId, cacheMessage);
            }
        });
    }

    private Message messageBuilder(Long senderId, String content, Long replyId, Long channelId) {
        Channel channel = channelRepository.getReferenceById(channelId);
        LocalDateTime now = LocalDateTime.now();
        return Message.builder()
                .messageId(snowflakeIdGenerator.nextId())
                .content(content)
                .createAt(now)
                .replyToId(replyId)
                .status(EntityStatus.DEFAULT.getValue())
                .updateAt(now)
                .senderId(senderId)
                .channel(channel)
                .channelId(channelId)
                .build();
    }

    private InternalEvent<MessagePayload> internalEventBuilder(Message message, Long channelId) {
        MessagePayload payload = MessagePayload.builder()
                .messageId(message.getMessageId())
                .content(message.getContent())
                .createAt(message.getCreateAt())
                .replyToId(message.getReplyToId())
                .status(message.getStatus())
                .updateAt(message.getUpdateAt())
                .senderId(message.getSenderId())
                .channelId(channelId)
                .build();

        return InternalEvent.<MessagePayload>builder()
                .payload(payload)
                .eventType(RealtimeEvent.CREATE_MESSAGE.getEventName())
                .destination(WebsocketDestination.CHANNEL.getDestination(channelId))
                .build();
    }
}
