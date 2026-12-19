package com.github.peacockxt.service.provider;

import com.github.peacockxt.infrastructure.cache.MembershipRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.models.Membership;
import com.github.peacockxt.repository.implementation.MembershipRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
@RequiredArgsConstructor
public class MembershipProvider {

    private final MembershipRepository membershipRepository;
    private final MembershipRedisDao membershipRedisDao;

    public Optional<CacheMembership> findById(Long membershipId) {
        if (membershipId == null) {
            return Optional.empty();
        }
        Membership membership = membershipRepository.getMembershipByMembershipId(membershipId);
        if (membership == null) {
            return Optional.empty();
        }
        CacheMembership cacheMembership = toCacheMembership(membership);
        membershipRedisDao.saveMembershipByUserAndTeam(cacheMembership);
        return Optional.of(cacheMembership);
    }

    public Optional<CacheMembership> findByUserAndTeam(Long userId, Long teamId) {
        if (userId == null || teamId == null) {
            return Optional.empty();
        }
        CacheMembership cached = membershipRedisDao.getMembershipByUserAndTeam(userId, teamId);
        if (cached != null) {
            return Optional.of(cached);
        }

        Membership membership = membershipRepository.findByUserIdAndTeamId(userId, teamId).orElse(null);
        if (membership == null) {
            return Optional.empty();
        }

        CacheMembership cacheMembership = toCacheMembership(membership);
        membershipRedisDao.saveMembershipByUserAndTeam(cacheMembership);
        return Optional.of(cacheMembership);
    }

    public Set<Long> getActiveTeamIdsOfUser(Long userId) {
        if (userId == null) {
            return Collections.emptySet();
        }
        Set<Long> cachedIds = membershipRedisDao.getAllTeamIdsOfUser(userId);
        if (cachedIds != null && !cachedIds.isEmpty()) {
            return cachedIds;
        }
        List<Long> dbIds = membershipRepository.findActiveTeamIdsByUserId(userId);
        if (dbIds != null && !dbIds.isEmpty()) {
            membershipRedisDao.saveAllTeamIdsToUser(dbIds, userId);
            return new HashSet<>(dbIds);
        }
        return Collections.emptySet();
    }

    public static CacheMembership toCacheMembership(Membership membership) {
        if (membership == null) {
            return null;
        }
        return CacheMembership.builder()
                .membershipId(membership.getMembershipId())
                .userId(membership.getUserId())
                .teamId(membership.getTeamId())
                .role(membership.getRole())
                .status(membership.getStatus())
                .joinedAt(membership.getJoinedAt())
                .build();
    }
}