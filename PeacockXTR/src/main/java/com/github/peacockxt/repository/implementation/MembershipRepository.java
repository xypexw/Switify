package com.github.peacockxt.repository.implementation;

import com.github.peacockxt.models.Membership;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface MembershipRepository extends JpaRepository<Membership, Long> {

    // --- Projections ---

    @Query("""
            SELECT m.teamId
            FROM Membership m
            WHERE m.userId = :userId
              AND m.status = 'ACTIVE'
            """)
    List<Long> findActiveTeamIdsByUserId(@Param("userId") Long userId);

    @Query("""
            SELECT m.userId
            FROM Membership m
            WHERE m.teamId = :teamId
              AND m.status = 'ACTIVE'
            """)
    List<Long> findActiveUserIdsByTeamId(@Param("teamId") Long teamId);

    // --- Lookups ---

    Membership getMembershipByMembershipId(Long membershipId);

    @Query("""
            SELECT m
            FROM Membership m
            WHERE m.userId = :userId
              AND m.teamId = :teamId
            """)
    Optional<Membership> findByUserIdAndTeamId(
            @Param("userId") Long userId,
            @Param("teamId") Long teamId
    );

    @Query("""
            SELECT m
            FROM Membership m
            WHERE m.userId = :userId
              AND m.teamId IN :teamIds
            """)
    List<Membership> findByUserIdAndTeamIdIn(
            @Param("userId") Long userId,
            @Param("teamIds") Collection<Long> teamIds
    );

    @Query("""
            SELECT m
            FROM Membership m
            WHERE m.teamId = :teamId
              AND m.userId IN :userIds
            """)
    List<Membership> findByTeamIdAndUserIdIn(
            @Param("teamId") Long teamId,
            @Param("userIds") Collection<Long> userIds
    );

    @Query("""
            SELECT m
            FROM Membership m
            WHERE m.teamId = :teamId
              AND m.status = :status
            ORDER BY m.joinedAt ASC
            """)
    List<Membership> findByTeamIdAndStatus(
            @Param("teamId") Long teamId,
            @Param("status") String status
    );

    @Query("""
            SELECT m
            FROM Membership m
            WHERE m.teamId = :teamId
              AND m.status <> 'DELETED'
            """)
    List<Membership> findNonDeletedByTeamId(@Param("teamId") Long teamId);

    // --- Aggregations ---

    @Query("""
            SELECT COUNT(m)
            FROM Membership m
            WHERE m.teamId = :teamId
              AND m.role = :role
              AND m.status = :status
            """)
    long countByTeamIdAndRoleAndStatus(
            @Param("teamId") Long teamId,
            @Param("role") String role,
            @Param("status") String status
    );

    // --- Updates ---

    @Modifying
    @Query("""
            UPDATE Membership m
            SET m.status = 'DELETED',
                m.updatedAt = :updatedAt
            WHERE m.teamId = :teamId
              AND m.status <> 'DELETED'
            """)
    int softDeleteAllByTeamId(
            @Param("teamId") Long teamId,
            @Param("updatedAt") LocalDateTime updatedAt
    );
}