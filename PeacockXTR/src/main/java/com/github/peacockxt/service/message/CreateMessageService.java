package com.github.peacockxt.service.message;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.MessagePayload;
import com.github.peacockxt.infrastructure.cache.MessageRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMessage;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Channel;
import com.github.peacockxt.models.Message;
import com.github.peacockxt.policy.MessagePolicy;
import com.github.peacockxt.repository.implementation.ChannelRepository;
import com.github.peacockxt.repository.implementation.MessageRepository;
import com.github.peacockxt.service.SnowflakeIdGenerator;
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
public class CreateMessageService {

    private final MessageRepository messageRepository;
    private final MessageRedisDao messageRedisDao;
    private final ChannelRepository channelRepository;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final MessagePolicy messagePolicy;

    private final LocalEventDispatcher localEventDispatcher;
    private static final String DEFAULT_STATUS = "DEFAULT";
    private static final String event_name = "CREATE_MESSAGE";

    @Transactional
    public void createMessage(Long senderId, String content, Long replyId, Long channelId, Long membershipId) {
        // Use the 5-arg overload to also validate non-blank content and same-channel replyId
        messagePolicy.validateCanCreateMessage(channelId, membershipId, senderId, content, replyId);

        Message message = messageBuilder(senderId, content, replyId, channelId);
        messageRepository.save(message);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(message, channelId));

        CacheMessage cacheMessage = CacheMessage.builder()
                .messageId(message.getMessageId())
                .content(message.getContent())
                .senderId(message.getSenderId())
                .createAt(message.getCreateAt())
                .updateAt(message.getUpdateAt())
                .status(message.getStatus())
                .replyToId(message.getReplyToId())
                .channelId(channelId)
                .build();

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
                .status(DEFAULT_STATUS)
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
                .eventType(event_name)
                .destination(WebsocketDestination.CHANNEL.getDestination(channelId))
                .build();
    }
}
