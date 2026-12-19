package com.github.peacockxt.service.team;

import com.github.peacockxt.dto.response.TeamResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.TeamChannelRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.MembershipProvider;
import com.github.peacockxt.service.provider.TeamProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@Slf4j
@RequiredArgsConstructor
public class ReadTeamService {

    private static final int MAX_BULK_TEAMS = 100;

    private final TeamRepository teamRepository;
    private final TeamChannelRedisDao teamChannelRedisDao;
    private final AccessGuard accessGuard;
    private final MembershipProvider membershipProvider;

    /**
     * Reads a single team. Strictly enforces ACTIVE membership via {@link AccessGuard}:
     * PENDING, DELETED, or non-members are immediately rejected with 403 Forbidden.
     */
    public TeamResponse getTeamById(Long userId, Long teamId) {
        AccessGuard.TeamAccess access = accessGuard.requireTeamAccess(userId, teamId);
        return toResponse(access.team());
    }

    /**
     * Bulk read API: filters out non-member, PENDING, DELETED-membership, and soft-deleted teams.
     */
    public List<TeamResponse> getTeamForBulkAPI(Long userId, List<Long> teamIds) {
        accessGuard.requireActiveCaller(userId);
        if (teamIds == null || teamIds.isEmpty()) {
            return Collections.emptyList();
        }
        if (teamIds.size() > MAX_BULK_TEAMS) {
            throw AppException.badRequest("Maximum " + MAX_BULK_TEAMS + " teamIds per request");
        }

        // Scope filter: retain ONLY deduplicated teamIds where the caller holds an ACTIVE membership
        // (PENDING and DELETED memberships are excluded)
        Set<Long> activeTeamIds = membershipProvider.getActiveTeamIdsOfUser(userId);
        if (activeTeamIds.isEmpty()) {
            return Collections.emptyList();
        }

        List<Long> uniqueIds = new ArrayList<>();
        for (Long id : new LinkedHashSet<>(teamIds)) {
            if (id != null && activeTeamIds.contains(id)) {
                uniqueIds.add(id);
            }
        }
        if (uniqueIds.isEmpty()) {
            return Collections.emptyList();
        }

        List<CacheTeam> teamsInCache = teamChannelRedisDao.getAllTeamInfo(uniqueIds);
        Map<Long, CacheTeam> teamMap = new HashMap<>(uniqueIds.size());
        if (teamsInCache != null) {
            for (CacheTeam t : teamsInCache) {
                if (t != null) {
                    teamMap.put(t.getTeamId(), t);
                }
            }
        }

        List<Long> missingIds = new ArrayList<>();
        for (Long id : uniqueIds) {
            if (!teamMap.containsKey(id)) {
                missingIds.add(id);
            }
        }

        if (!missingIds.isEmpty()) {
            List<Team> teamsFromDatabase = teamRepository.getTeamsByTeamIds(missingIds);
            List<CacheTeam> toCache = new ArrayList<>(teamsFromDatabase.size());
            for (Team entity : teamsFromDatabase) {
                if (EntityStatus.DELETED.matches(entity.getStatus())) {
                    continue;
                }
                CacheTeam cacheTeam = TeamProvider.toCacheTeam(entity);
                teamMap.put(cacheTeam.getTeamId(), cacheTeam);
                toCache.add(cacheTeam);
            }
            if (!toCache.isEmpty()) {
                teamChannelRedisDao.saveTeamInfoBatch(toCache);
            }
        }

        List<CacheTeam> result = new ArrayList<>(uniqueIds.size());
        for (Long id : uniqueIds) {
            CacheTeam team = teamMap.get(id);
            if (team != null) {
                result.add(team);
            }
        }

        return responses(result);
    }

    List<TeamResponse> responses(List<CacheTeam> teams) {
        List<TeamResponse> responses = new ArrayList<>();
        for (CacheTeam team : teams) {
            if (team != null && !EntityStatus.DELETED.matches(team.getStatus())) {
                responses.add(toResponse(team));
            }
        }
        return responses;
    }

    private TeamResponse toResponse(CacheTeam team) {
        return TeamResponse.builder()
                .teamId(team.getTeamId())
                .name(team.getName())
                .description(team.getDescription())
                .status(team.getStatus())
                .type(team.getType())
                .build();
    }
}
