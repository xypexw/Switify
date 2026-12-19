package com.github.peacockxt.service.membership;

import com.github.peacockxt.dto.response.MembershipResponse;
import com.github.peacockxt.exception.AppException;
import com.github.peacockxt.infrastructure.cache.MembershipRedisDao;
import com.github.peacockxt.infrastructure.cache.models.CacheMembership;
import com.github.peacockxt.models.Membership;
import com.github.peacockxt.models.constant.MembershipStatus;
import com.github.peacockxt.models.constant.TeamRole;
import com.github.peacockxt.repository.implementation.MembershipRepository;
import com.github.peacockxt.security.guard.AccessGuard;
import com.github.peacockxt.service.provider.MembershipProvider;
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
public class UpdateMembershipService {

    private final MembershipRepository membershipRepository;
    private final MembershipRedisDao membershipRedisDao;
    private final AccessGuard accessGuard;

    /**
     * Admin/Owner action: updates the role of an ACTIVE member within the same team.
     */
    @Transactional
    public void updateMembership(Long teamId, Long targetMembershipId, String role, Long updaterId) {
        accessGuard.requireTeamAdmin(updaterId, teamId);

        String normalizedRole = TeamRole.normalizeAssignable(role);
        if (normalizedRole == null) {
            throw AppException.badRequest("Role must be one of ADMIN, LEADER, MEMBER, READER");
        }

        Membership target = membershipRepository.getMembershipByMembershipId(targetMembershipId);
        if (target == null || !teamId.equals(target.getTeamId())) {
            throw AppException.notFound("Membership not found in this team");
        }
        if (!MembershipStatus.isActive(target.getStatus())) {
            throw AppException.conflict("Only active memberships can have their role updated");
        }
        if (TeamRole.OWNER.matches(target.getRole())) {
            throw AppException.forbidden("Cannot modify team owner role");
        }

        target.setRole(normalizedRole);
        target.setUpdatedAt(LocalDateTime.now());
        membershipRepository.save(target);

        Long targetUserId = target.getUserId();
        afterCommit(() -> membershipRedisDao.removeMembershipByUserAndTeam(targetUserId, teamId));
    }

    /**
     * Admin/Owner-only action: approves a PENDING join request, transitioning it to ACTIVE.
     */
    @Transactional
    public MembershipResponse approveMembership(Long teamId, Long targetMembershipId, Long approverId) {
        accessGuard.requireTeamAdmin(approverId, teamId);

        Membership target = membershipRepository.getMembershipByMembershipId(targetMembershipId);
        if (target == null || !teamId.equals(target.getTeamId())) {
            throw AppException.notFound("Membership not found in this team");
        }
        if (!MembershipStatus.isPending(target.getStatus())) {
            throw AppException.conflict("Only pending memberships can be approved");
        }

        LocalDateTime now = LocalDateTime.now();
        target.setStatus(MembershipStatus.ACTIVE.getValue());
        target.setJoinedAt(now);
        target.setUpdatedAt(now);
        Membership saved = membershipRepository.save(target);

        CacheMembership cacheMembership = MembershipProvider.toCacheMembership(saved);
        Long targetUserId = saved.getUserId();
        afterCommit(() -> {
            membershipRedisDao.saveMembershipByUserAndTeam(cacheMembership);
            membershipRedisDao.addUserToTeamIndex(targetUserId, teamId);
            membershipRedisDao.addTeamToUserIndex(teamId, targetUserId);
        });

        return MembershipResponse.builder()
                .membershipId(cacheMembership.getMembershipId())
                .userId(cacheMembership.getUserId())
                .teamId(cacheMembership.getTeamId())
                .role(cacheMembership.getRole())
                .status(cacheMembership.getStatus())
                .build();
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
