package com.github.peacockxt.service.team;

import com.github.peacockxt.dto.event.InternalEvent;
import com.github.peacockxt.dto.event.TeamPayload;
import com.github.peacockxt.infrastructure.cache.TeamChannelRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.infrastructure.constants.WebsocketDestination;
import com.github.peacockxt.infrastructure.messagequeue.LocalEventDispatcher;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.customexception.BusinessLogicException;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.service.provider.MembershipProvider;
import com.github.peacockxt.service.provider.UserProvider;
import jakarta.transaction.Transactional;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;

@Service
@Slf4j
@AllArgsConstructor
public class UpdateTeamService {
    private final TeamRepository teamRepository;
    private final TeamChannelRedisDao teamChannelRedisDao;
    private final UserProvider userProvider;
    private final MembershipProvider membershipProvider;   // [FIX IDOR]
    private final LocalEventDispatcher localEventDispatcher; // [FIX MISSING EVENT]

    private final String event_name = "UPDATE_TEAM";
    private final String UPDATED_STATUS = "UPDATED";
    private final String DELETED_STATUS = "DELETED";

    @Transactional
    public void updateTeamService(Long teamId, Long userId, String description, String type) {
        if (userId == null || !userProvider.hasUser(userId)) {
            throw new BusinessLogicException("User does not exist or is invalid");
        }

        Team team = teamRepository.getTeamByTeamId(teamId);
        if (team == null) {
            throw new BusinessLogicException("Team does not exist");
        }

        // [FIX TOMBSTONE RESURRECTION] Cấm sửa team đã bị xóa mềm.
        if (DELETED_STATUS.equals(team.getStatus())) {
            throw new BusinessLogicException("Cannot update a deleted team");
        }

        // [FIX IDOR] Xác thực userId thực sự thuộc team này và có quyền OWNER/ADMIN.
        CacheMembership membership = membershipProvider.getMembershipByUserAndTeam(userId, teamId);
        if (membership == null) {
            throw new BusinessLogicException("User does not belong to this team");
        }
        if (!"OWNER".equals(membership.getRole()) && !"ADMIN".equals(membership.getRole())) {
            throw new BusinessLogicException("User does not have permission to update team");
        }

        team.setDescription(description);
        team.setType(type);
        team.setStatus(UPDATED_STATUS);
        team.setUpdateBy(userId);
        team.setUpdateAt(LocalDateTime.now());

        teamRepository.save(team);
        // [FIX MISSING EVENT] Gửi UPDATE_TEAM lên RabbitMQ (builder đã có sẵn).
        localEventDispatcher.dispatchToRabbitMQ(internalEventBuilder(team));

        CacheTeam cacheTeam = CacheTeam.builder()
                .teamId(team.getTeamId())
                .name(team.getName())
                .description(team.getDescription())
                .status(team.getStatus())
                .type(team.getType())
                .createAt(team.getCreateAt())
                .updateAt(team.getUpdateAt())
                .createBy(team.getCreateBy())
                .updateBy(team.getUpdateBy())
                .build();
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
                .eventType(event_name)
                .destination(WebsocketDestination.TEAM.getDestination(team.getTeamId()))
                .build();
    }
}
