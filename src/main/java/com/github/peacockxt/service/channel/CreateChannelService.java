package com.github.peacockxt.service.channel;

import com.github.peacockxt.dto.event.ChannelPayload;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.infrastructure.cache.TeamChannelRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheChannel;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Channel;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.ChannelRepository;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import com.github.peacockxt.service.provider.ChannelProvider;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class CreateChannelService {

    private final TeamChannelRedisDao teamChannelRedisDao;
    private final ChannelRepository channelRepository;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final TeamRepository teamRepository;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void createChannel(String name, String description, Long userId, Long teamId) {
        accessGuard.requireTeamWriter(userId, teamId);

        Channel channel = channelBuilder(name, description, userId, teamId);
        channelRepository.save(channel);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(channel, teamId));

        CacheChannel cacheChannel = ChannelProvider.toCacheChannel(channel);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                teamChannelRedisDao.addChannelToTeam(teamId, channel.getChannelId());
                teamChannelRedisDao.saveChannelInfo(channel.getChannelId(), cacheChannel);
            }
        });
    }

    private Channel channelBuilder(String name, String description, Long userId, Long teamId) {
        Team team = teamRepository.getReferenceById(teamId);
        LocalDateTime now = LocalDateTime.now();
        return Channel.builder()
                .channelId(snowflakeIdGenerator.nextId())
                .name(name)
                .description(description)
                .createBy(userId)
                .createAt(now)
                .updateAt(now)
                .updateBy(userId)
                .status(EntityStatus.DEFAULT.getValue())
                .team(team)
                .teamId(teamId)
                .build();
    }

    private InternalEvent<ChannelPayload> internalEventBuilder(Channel channel, Long teamId) {
        ChannelPayload payload = ChannelPayload.builder()
                .channelId(channel.getChannelId())
                .name(channel.getName())
                .description(channel.getDescription())
                .status(channel.getStatus())
                .createAt(channel.getCreateAt())
                .teamId(teamId)
                .build();

        return InternalEvent.<ChannelPayload>builder()
                .payload(payload)
                .eventType(RealtimeEvent.CREATE_CHANNEL.getEventName())
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .build();
    }
}
