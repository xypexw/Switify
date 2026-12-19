package com.github.peacockxt.service.channel;

import com.github.peacockxt.dto.event.ChannelPayload;
import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.MessageRedisDao;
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
public class DeleteChannelService {

    private final ChannelRepository channelRepository;
    private final TeamChannelRedisDao teamChannelRedisDao;
    private final MessageRedisDao messageRedisDao;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void deleteChannel(Long channelId, Long userId, Long teamId) {
        CacheMembership membership = accessGuard.requireTeamWriter(userId, teamId);

        Channel channel = channelRepository.getChannelByChannelId(channelId);
        if (channel == null || !teamId.equals(channel.getTeamId())) {
            throw AppException.notFound("Channel not found in this team");
        }
        if (EntityStatus.DELETED.matches(channel.getStatus())) {
            throw AppException.conflict("Channel is already deleted");
        }

        boolean isCreator = userId.equals(channel.getCreateBy());
        if (!isCreator && !TeamRole.isTeamAdmin(membership.getRole())) {
            throw AppException.forbidden("Only channel creator or team admin can delete this channel");
        }

        channel.setUpdateBy(userId);
        channel.setUpdateAt(LocalDateTime.now());
        channel.setStatus(EntityStatus.DELETED.getValue());

        channelRepository.save(channel);

        ChannelPayload payload = ChannelPayload.builder()
                .channelId(channelId)
                .teamId(teamId)
                .status(EntityStatus.DELETED.getValue())
                .build();
        localEventDispatcher.dispatchToRabbitMQ(InternalEvent.<ChannelPayload>builder()
                .payload(payload)
                .eventType(RealtimeEvent.DELETE_CHANNEL.getEventName())
                .destination(WebsocketDestination.TEAM.getDestination(teamId))
                .build());

        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                teamChannelRedisDao.deleteChannelInfo(channelId);
                teamChannelRedisDao.removeChannelIndexFromTeam(teamId, channelId);
                messageRedisDao.deleteChannelMsgIndex(channelId);
            }
        });
    }
}
