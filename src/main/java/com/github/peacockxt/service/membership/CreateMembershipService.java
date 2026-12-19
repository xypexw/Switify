package com.github.peacockxt.service.membership;

import com.github.peacockxt.dto.response.MembershipResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.MembershipRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.infrastructure.cache.models.CacheTeam;
import com.github.peacockxt.models.Membership;
import com.github.peacockxt.models.Team;
import com.github.peacockxt.models.User;
import com.github.peacockxt.models.constant.MembershipStatus;
import com.github.peacockxt.models.constant.TeamRole;
import com.github.peacockxt.models.constant.TeamType;
import com.github.peacockxt.repository.implementation.MembershipRepository;
import com.github.peacockxt.repository.implementation.TeamRepository;
import com.github.peacockxt.repository.implementation.UserRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.SnowflakeIdGenerator;
import com.github.peacockxt.service.provider.MembershipProvider;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class CreateMembershipService {

    private final MembershipRepository membershipRepository;
    private final TeamRepository teamRepository;
    private final UserRepository userRepository;
    private final MembershipRedisDao membershipRedisDao;
    private final SnowflakeIdGenerator snowflakeIdGenerator;
    private final AccessGuard accessGuard;

    /**
     * Internal helper used exclusively by {@code CreateTeamService} when minting
     * the initial ACTIVE OWNER membership for a newly created team.
     */
    @Transactional
    public void createOwnerMembership(Long userId, Long teamId) {
        LocalDateTime now = LocalDateTime.now();
        Membership membership = buildMembership(userId, teamId, TeamRole.OWNER.getValue(), MembershipStatus.ACTIVE.getValue(), now);
        membershipRepository.save(membership);

        CacheMembership cacheMembership = MembershipProvider.toCacheMembership(membership);
        afterCommit(() -> saveMembershipToCache(userId, teamId, cacheMembership, true));
    }

    /**
     * Admin/Owner action: directly adds a user to the team as ACTIVE (or reactivates/promotes
     * an existing DELETED/PENDING row for the same (userId, teamId) unique key).
     */
    @Transactional
    public MembershipResponse createMembership(Long adminUserId, Long targetUserId, Long teamId, String role) {
        accessGuard.requireTeamAdmin(adminUserId, teamId);

        String normalizedRole = TeamRole.normalizeAssignable(role);
        if (normalizedRole == null) {
            throw AppException.badRequest("Role must be one of ADMIN, LEADER, MEMBER, READER");
        }
        accessGuard.requireActiveTargetUser(targetUserId);

        LocalDateTime now = LocalDateTime.now();
        Optional<Membership> existingOpt = membershipRepository.findByUserIdAndTeamId(targetUserId, teamId);

        Membership saved;
        if (existingOpt.isPresent()) {
            Membership existing = existingOpt.get();
            if (MembershipStatus.isActive(existing.getStatus())) {
                throw AppException.conflict("User is already an active member of this team");
            }
            // Reactivate DELETED or promote PENDING row without violating uk_membership_user_team
            existing.setRole(normalizedRole);
            existing.setStatus(MembershipStatus.ACTIVE.getValue());
            existing.setJoinedAt(now);
            existing.setUpdatedAt(now);
            saved = membershipRepository.save(existing);
        } else {
            Membership created = buildMembership(targetUserId, teamId, normalizedRole, MembershipStatus.ACTIVE.getValue(), now);
            saved = membershipRepository.save(created);
        }

        CacheMembership cacheMembership = MembershipProvider.toCacheMembership(saved);
        afterCommit(() -> saveMembershipToCache(targetUserId, teamId, cacheMembership, true));
        return toResponse(cacheMembership);
    }

    /**
     * Self-service Join Team action:
     * - PUBLIC team  -> immediately ACTIVE (role = MEMBER)
     * - PRIVATE team -> PENDING approval (role = MEMBER)
     * - If a previous DELETED row exists for (userId, teamId), reactivates that row cleanly.
     */
    @Transactional
    public MembershipResponse joinTeam(Long userId, Long teamId) {
        accessGuard.requireActiveCaller(userId);
        CacheTeam team = accessGuard.requireActiveTeam(teamId);

        MembershipStatus targetStatus = TeamType.PUBLIC.matchesIgnoreCase(team.getType())
                ? MembershipStatus.ACTIVE
                : MembershipStatus.PENDING;

        LocalDateTime now = LocalDateTime.now();
        Optional<Membership> existingOpt = membershipRepository.findByUserIdAndTeamId(userId, teamId);

        Membership saved;
        if (existingOpt.isPresent()) {
            Membership existing = existingOpt.get();
            if (MembershipStatus.isActive(existing.getStatus())) {
                throw AppException.conflict("You are already an active member of this team");
            }
            if (MembershipStatus.isPending(existing.getStatus())) {
                throw AppException.conflict("Your join request is already pending approval");
            }
            // Reactivate DELETED membership to ACTIVE (PUBLIC) or PENDING (PRIVATE)
            existing.setRole(TeamRole.MEMBER.getValue());
            existing.setStatus(targetStatus.getValue());
            existing.setJoinedAt(now);
            existing.setUpdatedAt(now);
            saved = membershipRepository.save(existing);
        } else {
            Membership created = buildMembership(userId, teamId, TeamRole.MEMBER.getValue(), targetStatus.getValue(), now);
            saved = membershipRepository.save(created);
        }

        CacheMembership cacheMembership = MembershipProvider.toCacheMembership(saved);
        boolean isActive = (targetStatus == MembershipStatus.ACTIVE);
        afterCommit(() -> saveMembershipToCache(userId, teamId, cacheMembership, isActive));
        return toResponse(cacheMembership);
    }

    private void saveMembershipToCache(Long userId, Long teamId, CacheMembership membership, boolean addToActiveSets) {
        membershipRedisDao.saveMembershipByUserAndTeam(membership);
        if (addToActiveSets) {
            membershipRedisDao.addUserToTeamIndex(userId, teamId);
            membershipRedisDao.addTeamToUserIndex(teamId, userId);
        }
    }

    private void afterCommit(Runnable task) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private Membership buildMembership(Long userId, Long teamId, String role, String status, LocalDateTime now) {
        Team team = teamRepository.getReferenceById(teamId);
        User user = userRepository.getReferenceById(userId);

        return Membership.builder()
                .membershipId(snowflakeIdGenerator.nextId())
                .userId(userId)
                .teamId(teamId)
                .user(user)
                .team(team)
                .role(role)
                .status(status)
                .joinedAt(now)
                .updatedAt(now)
                .build();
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
