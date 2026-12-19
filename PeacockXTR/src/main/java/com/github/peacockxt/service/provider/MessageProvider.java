package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.MessageRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMessage;
import com.github.peacockxt.models.Message;
import com.github.peacockxt.repository.implementation.MessageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class MessageProvider {

    private final MessageRepository messageRepository;
    private final MessageRedisDao messageRedisDao;

    public Optional<CacheMessage> findById(Long messageId) {
        if (messageId == null) {
            return Optional.empty();
        }
        CacheMessage cached = messageRedisDao.getMessageData(messageId);
        if (cached != null) {
            return Optional.of(cached);
        }

        Message entity = messageRepository.getMessagesByMessageId(messageId);
        if (entity == null) {
            return Optional.empty();
        }

        CacheMessage cacheMessage = toCacheMessage(entity);
        messageRedisDao.saveMessagesBatch(Collections.singletonList(cacheMessage));
        return Optional.of(cacheMessage);
    }

    public static CacheMessage toCacheMessage(Message entity) {
        if (entity == null) {
            return null;
        }
        return CacheMessage.builder()
                .messageId(entity.getMessageId())
                .content(entity.getContent())
                .senderId(entity.getSenderId())
                .createAt(entity.getCreateAt())
                .updateAt(entity.getUpdateAt())
                .status(entity.getStatus())
                .replyToId(entity.getReplyToId())
                .channelId(entity.getChannelId())
                .build();
    }
}
