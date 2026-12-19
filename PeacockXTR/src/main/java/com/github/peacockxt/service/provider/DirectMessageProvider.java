package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.DirectMessageRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheDirectMessage;
import com.github.peacockxt.models.DirectMessage;
import com.github.peacockxt.repository.implementation.DirectMessageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class DirectMessageProvider {

    private final DirectMessageRepository directMessageRepository;
    private final DirectMessageRedisDao directMessageRedisDao;

    public Optional<CacheDirectMessage> findById(Long messageId) {
        if (messageId == null) {
            return Optional.empty();
        }
        CacheDirectMessage cached = directMessageRedisDao.getMessageData(messageId);
        if (cached != null) {
            return Optional.of(cached);
        }

        DirectMessage entity = directMessageRepository.getDirectMessageByMessageId(messageId);
        if (entity == null) {
            return Optional.empty();
        }

        CacheDirectMessage cacheDm = toCacheDirectMessage(entity);
        directMessageRedisDao.multiSetMessageData(Collections.singletonList(cacheDm));
        return Optional.of(cacheDm);
    }

    public static CacheDirectMessage toCacheDirectMessage(DirectMessage entity) {
        if (entity == null) {
            return null;
        }
        return CacheDirectMessage.builder()
                .messageId(entity.getMessageId())
                .content(entity.getContent())
                .senderId(entity.getSenderId())
                .status(entity.getStatus())
                .updatedAt(entity.getUpdatedAt())
                .createAt(entity.getCreateAt())
                .sendAt(entity.getSendAt())
                .replyToId(entity.getReplyToId())
                .sessionId(entity.getSessionId())
                .build();
    }
}
