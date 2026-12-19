package com.github.peacockxt.service.membership;

import com.github.peacockxt.dto.response.MembershipResponse;
import com.github.peacockxt.infrastructure.cache.MembershipRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.models.Membership;
import com.github.peacockxt.models.constant.MembershipStatus;
import com.github.peacockxt.repository.implementation.MembershipRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.MembershipProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@Slf4j
@RequiredArgsConstructor
public class ReadMembershipService {

    private final MembershipRepository membershipRepository;
    private final MembershipRedisDao membershipRedisDao;
    private final AccessGuard accessGuard;

    public MembershipResponse getSingleMembership(Long userId, Long teamId) {
        CacheMembership membership = accessGuard.requireTeamMember(userId, teamId);
        return toResponse(membership);
    }

    public List<MembershipResponse> getMemberMemberships(Long userId) {
        accessGuard.requireActiveCaller(userId);
        List<Long> teamIds = getTeamIdsOfUser(userId);
        List<CacheMembership> memberships = getActiveMembershipsOfUser(userId, teamIds);
        return buildResponses(memberships);
    }

    public List<MembershipResponse> getTeamMemberships(Long requesterId, Long teamId) {
        accessGuard.requireTeamMember(requesterId, teamId);
        List<Long> userIds = getUserIdsInTeam(teamId);
        List<CacheMembership> memberships = getActiveMembershipsInTeam(teamId, userIds);
        return buildResponses(memberships);
    }

    /**
     * Admin/Owner-only: lists all PENDING join requests for a team.
     */
    public List<MembershipResponse> getPendingTeamMemberships(Long requesterId, Long teamId) {
        accessGuard.requireTeamAdmin(requesterId, teamId);
        List<Membership> pending = membershipRepository.findByTeamIdAndStatus(teamId, MembershipStatus.PENDING.getValue());
        return pending.stream()
                .map(MembershipProvider::toCacheMembership)
                .map(this::toResponse)
                .toList();
    }

    private List<Long> getTeamIdsOfUser(Long userId) {
        Set<Long> cachedIds = membershipRedisDao.getAllTeamIdsOfUser(userId);
        if (cachedIds != null && !cachedIds.isEmpty()) {
            return new ArrayList<>(cachedIds);
        }

        List<Long> dbIds = membershipRepository.findActiveTeamIdsByUserId(userId);
        if (dbIds != null && !dbIds.isEmpty()) {
            membershipRedisDao.saveAllTeamIdsToUser(dbIds, userId);
        }
        return dbIds != null ? dbIds : Collections.emptyList();
    }

    private List<Long> getUserIdsInTeam(Long teamId) {
        Set<Long> cachedIds = membershipRedisDao.getAllUserIdsInTeam(teamId);
        if (cachedIds != null && !cachedIds.isEmpty()) {
            return new ArrayList<>(cachedIds);
        }

        List<Long> dbIds = membershipRepository.findActiveUserIdsByTeamId(teamId);
        if (dbIds != null && !dbIds.isEmpty()) {
            membershipRedisDao.saveAllUserIdsToTeam(dbIds, teamId);
        }
        return dbIds != null ? dbIds : Collections.emptyList();
    }

    private List<CacheMembership> getActiveMembershipsOfUser(Long userId, List<Long> teamIds) {
        if (teamIds == null || teamIds.isEmpty()) {
            return Collections.emptyList();
        }

        List<CacheMembership> cachedMemberships = membershipRedisDao.getMembershipsByUserAndTeams(userId, teamIds);
        Map<Long, CacheMembership> pool = new HashMap<>(teamIds.size());
        if (cachedMemberships != null) {
            for (CacheMembership m : cachedMemberships) {
                if (m != null && m.getTeamId() != null) {
                    pool.put(m.getTeamId(), m);
                }
            }
        }

        List<Long> missingTeamIds = new ArrayList<>();
        for (Long teamId : teamIds) {
            if (!pool.containsKey(teamId)) {
                missingTeamIds.add(teamId);
            }
        }

        if (!missingTeamIds.isEmpty()) {
            List<Membership> dbMemberships = membershipRepository.findByUserIdAndTeamIdIn(userId, missingTeamIds);
            List<CacheMembership> toCache = new ArrayList<>(dbMemberships.size());
            for (Membership entity : dbMemberships) {
                CacheMembership cacheMembership = MembershipProvider.toCacheMembership(entity);
                pool.put(cacheMembership.getTeamId(), cacheMembership);
                toCache.add(cacheMembership);
            }
            if (!toCache.isEmpty()) {
                membershipRedisDao.saveMembershipByUserAndTeamBatch(toCache);
            }
        }

        List<CacheMembership> result = new ArrayList<>(teamIds.size());
        for (Long teamId : teamIds) {
            CacheMembership m = pool.get(teamId);
            if (m != null && MembershipStatus.isActive(m.getStatus())) {
                result.add(m);
            }
        }
        return result;
    }

    private List<CacheMembership> getActiveMembershipsInTeam(Long teamId, List<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return Collections.emptyList();
        }

        List<CacheMembership> cachedMemberships = membershipRedisDao.getMembershipsByUsersAndTeam(userIds, teamId);
        Map<Long, CacheMembership> pool = new HashMap<>(userIds.size());
        if (cachedMemberships != null) {
            for (CacheMembership m : cachedMemberships) {
                if (m != null && m.getUserId() != null) {
                    pool.put(m.getUserId(), m);
                }
            }
        }

        List<Long> missingUserIds = new ArrayList<>();
        for (Long userId : userIds) {
            if (!pool.containsKey(userId)) {
                missingUserIds.add(userId);
            }
        }

        if (!missingUserIds.isEmpty()) {
            List<Membership> dbMemberships = membershipRepository.findByTeamIdAndUserIdIn(teamId, missingUserIds);
            List<CacheMembership> toCache = new ArrayList<>(dbMemberships.size());
            for (Membership entity : dbMemberships) {
                CacheMembership cacheMembership = MembershipProvider.toCacheMembership(entity);
                pool.put(cacheMembership.getUserId(), cacheMembership);
                toCache.add(cacheMembership);
            }
            if (!toCache.isEmpty()) {
                membershipRedisDao.saveMembershipByUserAndTeamBatch(toCache);
            }
        }

        List<CacheMembership> result = new ArrayList<>(userIds.size());
        for (Long userId : userIds) {
            CacheMembership m = pool.get(userId);
            if (m != null && MembershipStatus.isActive(m.getStatus())) {
                result.add(m);
            }
        }
        return result;
    }

    private List<MembershipResponse> buildResponses(List<CacheMembership> memberships) {
        return memberships.stream().map(this::toResponse).toList();
    }

    private MembershipResponse toResponse(CacheMembership m) {
        return MembershipResponse.builder()
                .membershipId(m.getMembershipId())
                .userId(m.getUserId())
                .teamId(m.getTeamId())
                .role(m.getRole())
                .status(m.getStatus())
                .build();
    }
}
