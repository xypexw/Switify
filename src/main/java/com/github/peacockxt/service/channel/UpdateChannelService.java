package com.github.peacockxt.service.channel;

import com.github.peacockxt.dto.event.ChannelPayload;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.TeamChannelRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Channel;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.models.constant.TeamRole;
import com.github.peacockxt.repository.implementation.ChannelRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
public class UpdateChannelService {

    private final ChannelRepository channelRepository;
    private final TeamChannelRedisDao teamChannelRedisDao;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void updateChannel(Long channelId, String name, String description, Long userId, Long teamId) {
        CacheMembership membership = accessGuard.requireTeamWriter(userId, teamId);

        Channel channel = channelRepository.getChannelByChannelId(channelId);
        if (channel == null || !teamId.equals(channel.getTeamId())) {
            throw AppException.notFound("Channel not found in this team");
        }
        if (EntityStatus.DELETED.matches(channel.getStatus())) {
            throw AppException.conflict("Cannot update a deleted channel");
        }

        boolean isCreator = userId.equals(channel.getCreateBy());
        if (!isCreator && !TeamRole.isTeamAdmin(membership.getRole())) {
            throw AppException.forbidden("Only channel creator or team admin can update this channel");
        }

        channel.setName(name);
        channel.setDescription(description);
        channel.setUpdateBy(userId);
        channel.setUpdateAt(LocalDateTime.now());
        channel.setStatus(EntityStatus.EDITED.getValue());

        channelRepository.save(channel);

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(channel, teamId));

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                teamChannelRedisDao.deleteChannelInfo(channelId);
            }
        });
    }

    private InternalEvent<ChannelPayload> internalEventBuilder(Channel channel, Long teamId) {
        ChannelPayload payload = ChannelPayload.builder()
                .channelId(channel.getChannelId())
                .name(channel.getName())
                .description(channel.getDescription())
                .status(channel.getStatus())
                .teamId(teamId)
                .build();

        return InternalEvent.<ChannelPayload>builder()
                .eventType(RealtimeEvent.UPDATE_CHANNEL.getEventName())
                .payload(payload)
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .build();
    }
}
