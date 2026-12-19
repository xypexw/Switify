package com.github.peacockxt.service.team;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.TeamPayload;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.EmojiRedisDao;
import com.github.peacockxt.infrastructure.cache.EventRedisDao;
import com.github.peacockxt.infrastructure.cache.PostRedisDao;
import com.github.peacockxt.infrastructure.cache.TeamChannelRedisDao;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.membership.DeleteMembershipService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@RequiredArgsConstructor
@Slf4j
public class DeleteTeamService {

    private final AccessGuard accessGuard;
    private final DeleteMembershipService deleteMembershipService;
    private final TeamRepository teamRepository;
    private final TeamChannelRedisDao teamChannelRedisDao;
    private final PostRedisDao postRedisDao;
    private final EventRedisDao eventRedisDao;
    private final EmojiRedisDao emojiRedisDao;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void deleteTeam(Long userId, Long teamId) {
        accessGuard.requireTeamAdmin(userId, teamId);

        Team team = teamRepository.getTeamByTeamId(teamId);
        if (team == null || EntityStatus.DELETED.matches(team.getStatus())) {
            throw AppException.notFound("Team not found");
        }

        team.setStatus(EntityStatus.DELETED.getValue());
        team.setUpdateBy(userId);
        team.setUpdateAt(LocalDateTime.now());

        teamRepository.save(team);
        deleteMembershipService.softDeleteTeamMemberships(teamId);
        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(team));

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evictTeamCaches(teamId);
                }
            });
        } else {
            evictTeamCaches(teamId);
        }
    }

    private void evictTeamCaches(Long teamId) {
        teamChannelRedisDao.deleteTeamInfo(teamId);
        teamChannelRedisDao.removeAllChannelIndexesInTeam(teamId);
        postRedisDao.deleteTeamPostIndex(teamId);
        eventRedisDao.deleteTeamEventIndex(teamId);
        emojiRedisDao.deleteAllTeamEmojis(teamId);
    }

    InternalEvent<TeamPayload> internalEventBuilder(Team team) {
        TeamPayload payload = TeamPayload.builder()
                .teamId(team.getTeamId())
                .status(team.getStatus())
                .build();
        return InternalEvent.<TeamPayload>builder()
                .payload(payload)
                .eventType(RealtimeEvent.DELETE_TEAM.getEventName())
                .destination(WebsocketDestination.TEAM.getDestination(team.getTeamId()))
                .build();
    }
}
