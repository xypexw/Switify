package com.github.peacockxt.service.storage;

import com.github.peacockxt.dto.event.EmojiPayload;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.response.EmojiResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.EmojiRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheCustomEmoji;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.infrastructure.storage.PublicStorageUploader;
import com.github.peacockxt.models.CustomEmoji;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.CustomEmojiRepository;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.RedisRetryManager;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Slf4j
public class EmojiService {

    private final EmojiRedisDao emojiRedisDao;
    private final CustomEmojiRepository customEmojiRepository;
    private final TeamRepository teamRepository;
    private final LocalEventDispatcher localEventDispatcher;
    private final AccessGuard accessGuard;
    private final RedisRetryManager redisRetryManager;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final PublicStorageUploader publicStorageUploader;

    @Transactional
    public void createEmoji(Long teamId, Long userId, String name, String objectKey) {
        accessGuard.requireTeamWriter(userId, teamId);

        customEmojiRepository.findDeletedEmoji(teamId, name).ifPresent(deleted -> {
            customEmojiRepository.delete(deleted);
            customEmojiRepository.flush();
        });

        CustomEmoji customEmoji = new CustomEmoji();
        customEmoji.setEmojiId(snowflakeIdGenerator.nextId());
        customEmoji.setCreateBy(userId);
        customEmoji.setTeam(teamRepository.getReferenceById(teamId));
        customEmoji.setTeamId(teamId);
        customEmoji.setImageUrl(objectKey);
        customEmoji.setEmojiName(name);
        customEmoji.setStatus(EntityStatus.DEFAULT.getValue());
        customEmojiRepository.save(customEmoji);

        EmojiPayload payload = EmojiPayload.builder()
                .emojiId(customEmoji.getEmojiId())
                .imageUrl(customEmoji.getImageUrl())
                .status(EntityStatus.DEFAULT.getValue())
                .build();

        localEventDispatcher.dispatchToRabbitMQ(InternalEvent.<EmojiPayload>builder()
                .payload(payload)
                .eventType(RealtimeEvent.CREATE_EMOJI.getEventName())
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .build());

        executeAfterCommit(() -> emojiRedisDao.deleteAllTeamEmojis(teamId));
    }

    @Transactional
    public void deleteEmoji(Long teamId, Long userId, String emojiName) {
        accessGuard.requireTeamWriter(userId, teamId);

        CustomEmoji customEmoji = customEmojiRepository.getCustomEmojiByTeamIdAndEmojiName(teamId, emojiName);
        if (customEmoji == null) {
            throw AppException.notFound("Emoji not found");
        }

        String oldImageUrl = customEmoji.getImageUrl();
        customEmoji.setStatus(EntityStatus.DELETED.getValue());
        customEmojiRepository.save(customEmoji);

        EmojiPayload payload = EmojiPayload.builder()
                .emojiId(customEmoji.getEmojiId())
                .status(EntityStatus.DELETED.getValue())
                .build();

        localEventDispatcher.dispatchToRabbitMQ(InternalEvent.<EmojiPayload>builder()
                .payload(payload)
                .eventType(RealtimeEvent.DELETE_EMOJI.getEventName())
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .build());

        executeAfterCommit(() -> {
            emojiRedisDao.deleteEmoji(teamId, emojiName);
            if (oldImageUrl != null && oldImageUrl.startsWith("emojis/")) {
                publicStorageUploader.deleteObject(oldImageUrl);
            }
        });
    }

    public List<EmojiResponse> getAllCustomEmojisOfTeam(Long teamId, Long userId) {
        accessGuard.requireTeamMember(userId, teamId);

        Map<String, CacheCustomEmoji> map = emojiRedisDao.getAllEmojis(teamId);
        if (map != null && !map.isEmpty()) {
            List<CacheCustomEmoji> emojis = new ArrayList<>(map.values());
            return emojiResponsesBuilder(emojis);
        }

        List<CustomEmoji> customEmojiList = customEmojiRepository.getCustomEmojisByTeamId(teamId, EntityStatus.DEFAULT.getValue());
        List<CacheCustomEmoji> cacheEmojis = new ArrayList<>(customEmojiList.size());
        for (CustomEmoji entity : customEmojiList) {
            cacheEmojis.add(toCacheEmoji(entity));
        }
        if (!cacheEmojis.isEmpty()) {
            emojiRedisDao.setAllEmoji(teamId, cacheEmojis);
        }
        return emojiResponsesBuilder(cacheEmojis);
    }

    private void executeAfterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        task.run();
                    } catch (Exception e) {
                        log.error("Failed to execute task after transaction commit: {}", e.getMessage(), e);
                        redisRetryManager.execute(task);
                    }
                }
            });
        } else {
            redisRetryManager.execute(task);
        }
    }

    List<EmojiResponse> emojiResponsesBuilder(List<CacheCustomEmoji> customEmojiList) {
        List<EmojiResponse> emojiResponses = new ArrayList<>();
        for (CacheCustomEmoji customEmoji : customEmojiList) {
            if (customEmoji == null || EntityStatus.DELETED.matches(customEmoji.getStatus())) {
                continue;
            }
            EmojiResponse emojiResponse = new EmojiResponse();
            emojiResponse.setEmojiName(customEmoji.getEmojiName());
            emojiResponse.setObjectName(customEmoji.getImageUrl());
            emojiResponses.add(emojiResponse);
        }
        return emojiResponses;
    }

    private CacheCustomEmoji toCacheEmoji(CustomEmoji entity) {
        return CacheCustomEmoji.builder()
                .emojiId(entity.getEmojiId())
                .emojiName(entity.getEmojiName())
                .imageUrl(entity.getImageUrl())
                .createBy(entity.getCreateBy())
                .teamId(entity.getTeamId())
                .status(entity.getStatus())
                .build();
    }
}
