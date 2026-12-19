package com.github.peacockxt.models;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.github.peacockxt.models.constant.MembershipStatus;
import jakarta.persistence.*;
import lombok.*;

import java.io.Serializable;
import java.time.LocalDateTime;

@Entity
@Table(
        name = "membership",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uk_membership_user_team",
                        columnNames = {"user_id", "team_id"}
                )
        },
        indexes = {
                @Index(
                        name = "idx_membership_team_user",
                        columnList = "team_id,user_id"
                ),
                @Index(
                        name = "idx_membership_team_status",
                        columnList = "team_id,status"
                )
        }
)
@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class Membership implements Serializable {

    @Id
    @Column(name = "membership_id")
    private Long membershipId;

    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "user_id", insertable = false, updatable = false)
    private Long userId;

    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "team_id", nullable = false)
    private Team team;

    @Column(name = "team_id", insertable = false, updatable = false)
    private Long teamId;

    @Column(nullable = false)
    private String role;

    @Builder.Default
    @Column(name = "status", nullable = false, length = 32)
    private String status = MembershipStatus.ACTIVE.getValue();

    @Column(name = "joined_at")
    private LocalDateTime joinedAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
}
