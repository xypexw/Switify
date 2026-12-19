package com.github.peacockxt.service.membership;

import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.MembershipRedisDao;
import com.github.peacockxt.models.Membership;
import com.github.peacockxt.models.constant.MembershipStatus;
import com.github.peacockxt.models.constant.TeamRole;
import com.github.peacockxt.repository.implementation.MembershipRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class DeleteMembershipService {

    private final MembershipRepository membershipRepository;
    private final MembershipRedisDao membershipRedisDao;
    private final AccessGuard accessGuard;

    /**
     * Soft-deletes a membership (ACTIVE -> DELETED or PENDING -> DELETED).
     * Allowed for:
     * - The user themselves (leave team or cancel own pending request), except the last active OWNER.
     * - An active ADMIN or OWNER of the same team (kick member or reject pending request), except removing an OWNER.
     */
    @Transactional
    public void deleteMembership(Long teamId, Long targetMembershipId, Long requesterId) {
        accessGuard.requireAuthenticatedUserId(requesterId);
        accessGuard.requireActiveTeam(teamId);

        Membership target = membershipRepository.getMembershipByMembershipId(targetMembershipId);
        if (target == null || !teamId.equals(target.getTeamId())) {
            throw AppException.notFound("Membership not found in this team");
        }
        if (MembershipStatus.isDeleted(target.getStatus())) {
            throw AppException.conflict("Membership is already deleted");
        }

        boolean isSelf = requesterId.equals(target.getUserId());
        if (!isSelf) {
            accessGuard.requireTeamAdmin(requesterId, teamId);
            if (MembershipStatus.isActive(target.getStatus()) && TeamRole.OWNER.matches(target.getRole())) {
                throw AppException.forbidden("Cannot remove team owner");
            }
        } else if (MembershipStatus.isActive(target.getStatus()) && TeamRole.OWNER.matches(target.getRole())) {
            long ownerCount = membershipRepository.countByTeamIdAndRoleAndStatus(
                    teamId, TeamRole.OWNER.getValue(), MembershipStatus.ACTIVE.getValue()
            );
            if (ownerCount <= 1) {
                throw AppException.conflict("Last team owner cannot leave; delete the team instead");
            }
        }

        Long targetUserId = target.getUserId();

        target.setStatus(MembershipStatus.DELETED.getValue());
        target.setUpdatedAt(LocalDateTime.now());
        membershipRepository.save(target);

        afterCommit(() -> evictMembershipFromCache(teamId, targetUserId));
    }

    /**
     * Bulk soft-deletes all ACTIVE and PENDING memberships of a deleted team and evicts Redis caches.
     * Moved out of {@code MembershipProvider} to keep Providers pure read-only.
     */
    @Transactional
    public void softDeleteTeamMemberships(Long teamId) {
        List<Membership> nonDeleted = membershipRepository.findNonDeletedByTeamId(teamId);
        if (nonDeleted.isEmpty()) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        membershipRepository.softDeleteAllByTeamId(teamId, now);

        List<Long> userIds = new ArrayList<>(nonDeleted.size());
        for (Membership m : nonDeleted) {
            userIds.add(m.getUserId());
        }

        afterCommit(() -> {
            membershipRedisDao.removeMembershipByUserAndTeamBatch(teamId, userIds);
            membershipRedisDao.removeTeamFromUsersBatch(teamId, userIds);
            membershipRedisDao.deleteMembershipIndexTeamKey(teamId);
        });
    }

    private void evictMembershipFromCache(Long teamId, Long userId) {
        membershipRedisDao.removeMembershipByUserAndTeam(userId, teamId);
        membershipRedisDao.removeUserFromTeamIndex(userId, teamId);
        membershipRedisDao.removeTeamFromUserIndex(teamId, userId);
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
}
