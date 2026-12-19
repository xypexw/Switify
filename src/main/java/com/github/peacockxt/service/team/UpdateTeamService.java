package com.github.peacockxt.service.team;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.TeamPayload;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.TeamChannelRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.infrastructure.constants.RealtimeEvent;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.models.constant.TeamType;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.TeamProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@Slf4j
@RequiredArgsConstructor
public class UpdateTeamService {

    private final TeamRepository teamRepository;
    private final TeamChannelRedisDao teamChannelRedisDao;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void updateTeamService(Long teamId, Long userId, String description, String type) {
        accessGuard.requireTeamAdmin(userId, teamId);

        Team team = teamRepository.getTeamByTeamId(teamId);
        if (team == null || EntityStatus.DELETED.matches(team.getStatus())) {
            throw AppException.notFound("Team not found");
        }

        if (type != null && !type.isBlank()) {
            TeamType parsed = TeamType.parse(type);
            if (parsed == null) {
                throw AppException.badRequest("Team type must be PUBLIC or PRIVATE");
            }
            team.setType(parsed.getValue());
        }

        team.setDescription(description);
        team.setStatus(EntityStatus.UPDATED.getValue());
        team.setUpdateBy(userId);
        team.setUpdateAt(LocalDateTime.now());

        teamRepository.save(team);
        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(team));

        CacheTeam cacheTeam = TeamProvider.toCacheTeam(team);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    teamChannelRedisDao.saveTeamInfo(cacheTeam);
                }
            });
        } else {
            teamChannelRedisDao.saveTeamInfo(cacheTeam);
        }
    }

    InternalEvent<TeamPayload> internalEventBuilder(Team team) {
        TeamPayload payload = TeamPayload.builder()
                .teamId(team.getTeamId())
                .name(team.getName())
                .description(team.getDescription())
                .type(team.getType())
                .status(team.getStatus())
                .build();
        return InternalEvent.<TeamPayload>builder()
                .payload(payload)
                .eventType(RealtimeEvent.UPDATE_TEAM.getEventName())
                .destination(WebsocketDestination.TEAM.getDestination(team.getTeamId()))
                .build();
    }
}
