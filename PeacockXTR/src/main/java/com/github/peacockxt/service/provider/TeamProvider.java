package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.TeamChannelRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.constant.EntityStatus;
import com.github.peacockxt.repository.implementation.TeamRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class TeamProvider {

    private final TeamRepository teamRepository;
    private final TeamChannelRedisDao teamChannelRedisDao;

    public Optional<CacheTeam> findById(Long teamId) {
        if (teamId == null) {
            return Optional.empty();
        }
        CacheTeam cached = teamChannelRedisDao.getTeamInfo(teamId);
        if (cached != null) {
            return Optional.of(cached);
        }

        Team team = teamRepository.getTeamByTeamId(teamId);
        if (team == null) {
            return Optional.empty();
        }

        CacheTeam cacheTeam = toCacheTeam(team);
        teamChannelRedisDao.saveTeamInfo(cacheTeam);
        return Optional.of(cacheTeam);
    }

    public Map<Long, CacheTeam> findByIds(Collection<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<Long> uniqueIds = teamIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (uniqueIds.isEmpty()) {
            return Collections.emptyMap();
        }

        List<CacheTeam> cached = teamChannelRedisDao.getAllTeamInfo(uniqueIds);
        Map<Long, CacheTeam> pool = new HashMap<>(uniqueIds.size());
        if (cached != null) {
            for (CacheTeam t : cached) {
                if (t != null && t.getTeamId() != null) {
                    pool.put(t.getTeamId(), t);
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
            List<Team> fromDb = teamRepository.getTeamsByTeamIds(missingIds);
            List<CacheTeam> toCache = new ArrayList<>(fromDb.size());
            for (Team entity : fromDb) {
                CacheTeam cacheTeam = toCacheTeam(entity);
                pool.put(cacheTeam.getTeamId(), cacheTeam);
                if (!EntityStatus.DELETED.matches(cacheTeam.getStatus())) {
                    toCache.add(cacheTeam);
                }
            }
            if (!toCache.isEmpty()) {
                teamChannelRedisDao.saveTeamInfoBatch(toCache);
            }
        }

        return pool;
    }

    public static CacheTeam toCacheTeam(Team team) {
        if (team == null) {
            return null;
        }
        return CacheTeam.builder()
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
    }
}
