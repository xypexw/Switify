package com.github.peacockxt.controller;

import com.github.peacockxt.annotation.Idempotent;
import com.github.peacockxt.dto.request.createrequest.CreateMembershipRequest;
import com.github.peacockxt.dto.request.updaterequest.UpdateMembershipRequest;
import com.github.peacockxt.dto.response.MembershipResponse;
import com.github.peacockxt.service.membership.CreateMembershipService;
import com.github.peacockxt.service.membership.DeleteMembershipService;
import com.github.peacockxt.service.membership.ReadMembershipService;
import com.github.peacockxt.service.membership.UpdateMembershipService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@Slf4j
public class MembershipController {

    private final CreateMembershipService createMembershipService;
    private final ReadMembershipService readMembershipService;
    private final UpdateMembershipService updateMembershipService;
    private final DeleteMembershipService deleteMembershipService;

    // 1. READ APIs (GET)

    // 1.1 Retrieve all ACTIVE memberships within a specific team (requires active team membership)
    @GetMapping("/teams/{teamId}/memberships")
    public ResponseEntity<List<MembershipResponse>> getTeamMemberships(
            @PathVariable Long teamId,
            @RequestHeader("X-User-Id") Long requesterId
    ) {
        List<MembershipResponse> responses = readMembershipService.getTeamMemberships(requesterId, teamId);
        return ResponseEntity.ok(responses);
    }

    // 1.2 Retrieve all PENDING join requests for a team (ADMIN / OWNER only)
    @GetMapping("/teams/{teamId}/memberships/pending")
    public ResponseEntity<List<MembershipResponse>> getPendingTeamMemberships(
            @PathVariable Long teamId,
            @RequestHeader("X-User-Id") Long requesterId
    ) {
        List<MembershipResponse> responses = readMembershipService.getPendingTeamMemberships(requesterId, teamId);
        return ResponseEntity.ok(responses);
    }

    // 1.3 Retrieve all ACTIVE memberships associated with the authenticated user
    @GetMapping("/users/me/memberships")
    public ResponseEntity<List<MembershipResponse>> getMyMemberships(
            @RequestHeader("X-User-Id") Long userId
    ) {
        List<MembershipResponse> responses = readMembershipService.getMemberMemberships(userId);
        return ResponseEntity.ok(responses);
    }

    // 1.4 Retrieve the authenticated user's ACTIVE membership details within a given team
    @GetMapping("/teams/{teamId}/memberships/me")
    public ResponseEntity<MembershipResponse> getMyMembershipInTeam(
            @PathVariable Long teamId,
            @RequestHeader("X-User-Id") Long userId
    ) {
        MembershipResponse response = readMembershipService.getSingleMembership(userId, teamId);
        return ResponseEntity.ok(response);
    }

    // 2. WRITE APIs (POST, PUT, DELETE)

    // 2.1 Self-service join team (PUBLIC -> ACTIVE, PRIVATE -> PENDING; reactivates DELETED)
    @Idempotent
    @PostMapping("/teams/{teamId}/memberships/join")
    public ResponseEntity<MembershipResponse> joinTeam(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long teamId,
            @RequestHeader("X-User-Id") Long userId
    ) {
        MembershipResponse response = createMembershipService.joinTeam(userId, teamId);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    // 2.2 Add a new member to a team directly (ADMIN / OWNER only)
    @Idempotent
    @PostMapping("/teams/{teamId}/memberships")
    public ResponseEntity<MembershipResponse> addMemberToTeam(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long teamId,
            @RequestHeader("X-User-Id") Long adminUserId,
            @Valid @RequestBody CreateMembershipRequest request
    ) {
        MembershipResponse response = createMembershipService.createMembership(
                adminUserId,
                request.targetUserId(),
                teamId,
                request.role()
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    // 2.3 Approve a PENDING membership request -> ACTIVE (ADMIN / OWNER only)
    @Idempotent
    @PutMapping("/teams/{teamId}/memberships/{membershipId}/approve")
    public ResponseEntity<MembershipResponse> approveMembership(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long teamId,
            @PathVariable Long membershipId,
            @RequestHeader("X-User-Id") Long approverId
    ) {
        MembershipResponse response = updateMembershipService.approveMembership(teamId, membershipId, approverId);
        return ResponseEntity.ok(response);
    }

    // 2.4 Update an ACTIVE member's role (ADMIN / OWNER only)
    @Idempotent
    @PutMapping("/teams/{teamId}/memberships/{membershipId}")
    public ResponseEntity<Void> updateMembershipRole(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long teamId,
            @PathVariable Long membershipId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long updaterMembershipId,
            @RequestHeader("X-User-Id") Long updaterId,
            @Valid @RequestBody UpdateMembershipRequest request
    ) {
        updateMembershipService.updateMembership(teamId, membershipId, request.role(), updaterId);
        return ResponseEntity.ok().build();
    }

    // 2.5 Soft-delete a membership: kick/reject (ADMIN/OWNER) or leave/cancel own pending request
    @Idempotent
    @DeleteMapping("/teams/{teamId}/memberships/{membershipId}")
    public ResponseEntity<Void> deleteMembership(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long teamId,
            @PathVariable Long membershipId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long updaterMembershipId,
            @RequestHeader("X-User-Id") Long updaterId
    ) {
        deleteMembershipService.deleteMembership(teamId, membershipId, updaterId);
        return ResponseEntity.ok().build();
    }
}
