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
import com.github.peacockxt.service.SnowflakeIdGenerator;
import com.github.peacockxt.service.membership.CreateMembershipService;
import com.github.peacockxt.service.provider.TeamProvider;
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
public class CreateTeamService {

    private final TeamRepository teamRepository;
    private final TeamChannelRedisDao teamChannelRedisDao;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final CreateMembershipService createMembershipService;
    private final AccessGuard accessGuard;
    private final LocalEventDispatcher localEventDispatcher;

    @Transactional
    public void createTeam(Long userId, String description, String name, String type) {
        accessGuard.requireActiveCaller(userId);

        String resolvedType;
        if (type == null || type.isBlank()) {
            resolvedType = TeamType.PRIVATE.getValue();
        } else {
            TeamType parsed = TeamType.parse(type);
            if (parsed == null) {
                throw AppException.badRequest("Team type must be PUBLIC or PRIVATE");
            }
            resolvedType = parsed.getValue();
        }

        Team team = teamBuilder(description, name, resolvedType, userId);
        teamRepository.save(team);
        createMembershipService.createOwnerMembership(userId, team.getTeamId());

        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(team));

        CacheTeam cacheTeam = TeamProvider.toCacheTeam(team);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                teamChannelRedisDao.saveTeamInfo(cacheTeam);
            }
        });
    }

    private Team teamBuilder(String description, String name, String type, Long userId) {
        LocalDateTime now = LocalDateTime.now();
        return Team.builder()
                .teamId(snowflakeIdGenerator.nextId())
                .name(name)
                .description(description)
                .type(type)
                .status(EntityStatus.DEFAULT.getValue())
                .createAt(now)
                .createBy(userId)
                .updateBy(userId)
                .updateAt(now)
                .build();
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
                .eventType(RealtimeEvent.CREATE_TEAM.getEventName())
                .destination(WebsocketDestination.TEAM.getDestination(team.getTeamId()))
                .build();
    }
}
