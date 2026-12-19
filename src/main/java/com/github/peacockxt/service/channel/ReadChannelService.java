package com.github.peacockxt.service.channel;

import com.github.peacockxt.dto.response.ChannelResponse;
import com.github.peacockxt.infrastructure.cache.TeamChannelRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheChannel;
import com.github.peacockxt.models.Channel;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.ChannelRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.ChannelProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class ReadChannelService {

    private static final int CACHE_LIMIT = 500;
    private static final int PAGE_LIMIT = 40;

    private final ChannelRepository channelRepository;
    private final TeamChannelRedisDao teamChannelRedisDao;
    private final AccessGuard accessGuard;

    public List<ChannelResponse> readChannels(Long teamId, Long userId, Long cursorId) {
        accessGuard.requireTeamMember(userId, teamId);

        List<Long> channelIds = getChannelIds(teamId, cursorId);
        if (channelIds.isEmpty()) {
            return Collections.emptyList();
        }
        List<CacheChannel> channelList = getChannels(channelIds);
        return channelResponsesListBuilder(channelList);
    }

    List<Long> getChannelIds(Long teamId, Long cursorId) {
        Set<Long> cachedChannelIds = teamChannelRedisDao.getChannelIdsBeforeCursor(teamId, cursorId, PAGE_LIMIT);
        if (cachedChannelIds != null && !cachedChannelIds.isEmpty()) {
            return new ArrayList<>(cachedChannelIds);
        }

        if (cursorId == null) {
            Pageable pageable = PageRequest.of(0, CACHE_LIMIT);
            List<Long> idList = channelRepository.getIndexByChannelIdAndCursorId(teamId, Long.MAX_VALUE, pageable);
            if (idList == null || idList.isEmpty()) {
                return Collections.emptyList();
            }
            teamChannelRedisDao.saveChannelIndexesBatch(teamId, idList);
            return idList.subList(0, Math.min(idList.size(), PAGE_LIMIT));
        } else {
            Pageable pageable = PageRequest.of(0, PAGE_LIMIT);
            List<Long> idList = channelRepository.getIndexByChannelIdAndCursorId(teamId, cursorId, pageable);
            return (idList == null) ? Collections.emptyList() : idList;
        }
    }

    List<CacheChannel> getChannels(List<Long> channelIds) {
        if (channelIds == null || channelIds.isEmpty()) {
            return Collections.emptyList();
        }

        List<CacheChannel> cached = teamChannelRedisDao.multiGetChannelInfo(channelIds);
        Map<Long, CacheChannel> channelPool = new HashMap<>(channelIds.size());
        if (cached != null) {
            for (CacheChannel c : cached) {
                if (c != null) {
                    channelPool.put(c.getChannelId(), c);
                }
            }
        }

        List<Long> missingIds = new ArrayList<>();
        for (Long id : channelIds) {
            if (!channelPool.containsKey(id)) {
                missingIds.add(id);
            }
        }

        if (!missingIds.isEmpty()) {
            List<Channel> channelInDb = channelRepository.getChannelsByChannelIdIn(missingIds);
            List<CacheChannel> toCache = new ArrayList<>(channelInDb.size());
            for (Channel entity : channelInDb) {
                CacheChannel cacheChannel = ChannelProvider.toCacheChannel(entity);
                channelPool.put(cacheChannel.getChannelId(), cacheChannel);
                toCache.add(cacheChannel);
            }
            if (!toCache.isEmpty()) {
                teamChannelRedisDao.multiSetChannelInfo(toCache);
            }
        }

        List<CacheChannel> result = new ArrayList<>(channelIds.size());
        for (Long id : channelIds) {
            CacheChannel c = channelPool.get(id);
            if (c != null) {
                result.add(c);
            }
        }
        return result;
    }

    List<ChannelResponse> channelResponsesListBuilder(List<CacheChannel> channels) {
        List<ChannelResponse> result = new ArrayList<>();
        for (CacheChannel channel : channels) {
            if (channel != null && !EntityStatus.DELETED.matches(channel.getStatus())) {
                ChannelResponse channelResponse = new ChannelResponse();
                channelResponse.setChannelId(channel.getChannelId().toString());
                channelResponse.setName(channel.getName());
                channelResponse.setCreateBy(channel.getCreateBy());
                channelResponse.setDescription(channel.getDescription());
                channelResponse.setStatus(channel.getStatus());
                result.add(channelResponse);
            }
        }
        return result;
    }
}
