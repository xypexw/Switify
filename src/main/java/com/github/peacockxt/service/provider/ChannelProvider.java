package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.TeamChannelRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheChannel;
import com.github.peacockxt.models.Channel;
import com.github.peacockxt.repository.implementation.ChannelRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class ChannelProvider {

    private final ChannelRepository channelRepository;
    private final TeamChannelRedisDao teamChannelRedisDao;

    public Optional<CacheChannel> findById(Long channelId) {
        if (channelId == null) {
            return Optional.empty();
        }
        CacheChannel cached = teamChannelRedisDao.getChannelInfo(channelId);
        if (cached != null) {
            return Optional.of(cached);
        }

        Channel channel = channelRepository.getChannelByChannelId(channelId);
        if (channel == null) {
            return Optional.empty();
        }

        CacheChannel cacheChannel = toCacheChannel(channel);
        teamChannelRedisDao.saveChannelInfo(cacheChannel.getChannelId(), cacheChannel);
        return Optional.of(cacheChannel);
    }

    public Map<Long, CacheChannel> findByIds(Collection<Long> channelIds) {
        if (channelIds == null || channelIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<Long> uniqueIds = channelIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (uniqueIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<CacheChannel> cached = teamChannelRedisDao.multiGetChannelInfo(uniqueIds);
        Map<Long, CacheChannel> pool = new HashMap<>(uniqueIds.size());
        if (cached != null) {
            for (CacheChannel c : cached) {
                if (c != null && c.getChannelId() != null) {
                    pool.put(c.getChannelId(), c);
                }
            }
        }

        List<Long> missingIds = new ArrayList<>();
        for (Long id : uniqueIds) {
            if (!pool.containsKey(id)) {
                missingIds.add(id);
            }
        }

        if (!missingIds.isEmpty()) {
            List<Channel> fromDb = channelRepository.getChannelsByChannelIdIn(missingIds);
            List<CacheChannel> toCache = new ArrayList<>(fromDb.size());
            for (Channel entity : fromDb) {
                CacheChannel cacheChannel = toCacheChannel(entity);
                pool.put(cacheChannel.getChannelId(), cacheChannel);
                toCache.add(cacheChannel);
            }
            if (!toCache.isEmpty()) {
                teamChannelRedisDao.multiSetChannelInfo(toCache);
            }
        }

        return pool;
    }

    public static CacheChannel toCacheChannel(Channel channel) {
        if (channel == null) {
            return null;
        }
        return CacheChannel.builder()
                .channelId(channel.getChannelId())
                .name(channel.getName())
                .description(channel.getDescription())
                .status(channel.getStatus())
                .createBy(channel.getCreateBy())
                .updateBy(channel.getUpdateBy())
                .createAt(channel.getCreateAt())
                .updateAt(channel.getUpdateAt())
                .teamId(channel.getTeamId())
                .build();
    }
}
