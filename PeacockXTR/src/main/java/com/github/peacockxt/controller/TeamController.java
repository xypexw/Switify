package com.github.peacockxt.controller;

import com.github.peacockxt.annotation.Idempotent;
import com.github.peacockxt.dto.request.createrequest.CreateTeamRequest;
import com.github.peacockxt.dto.request.updaterequest.UpdateTeamRequest;
import com.github.peacockxt.dto.response.TeamResponse;
import com.github.peacockxt.service.team.CreateTeamService;
import com.github.peacockxt.service.team.DeleteTeamService;
import com.github.peacockxt.service.team.ReadTeamService;
import com.github.peacockxt.service.team.UpdateTeamService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/teams")
@RequiredArgsConstructor
@Slf4j
public class TeamController {

    private final ReadTeamService readTeamService;
    private final CreateTeamService createTeamService;
    private final UpdateTeamService updateTeamService;
    private final DeleteTeamService deleteTeamService;

    // 1. READ TEAMS LIST VIA BULK API (GET) - filters out non-member / PENDING / DELETED memberships
    @GetMapping
    public ResponseEntity<List<TeamResponse>> getTeams(
            @RequestHeader(value = "X-User-Id", required = false) Long userId,
            @RequestParam List<Long> teamIds
    ) {
        List<TeamResponse> responses = readTeamService.getTeamForBulkAPI(userId, teamIds);
        return ResponseEntity.ok(responses);
    }

    // 1.1 READ SINGLE TEAM (GET) - strictly rejects PENDING / DELETED / non-member with 403
    @GetMapping("/{teamId}")
    public ResponseEntity<TeamResponse> getTeamById(
            @PathVariable Long teamId,
            @RequestHeader(value = "X-User-Id", required = false) Long userId
    ) {
        TeamResponse response = readTeamService.getTeamById(userId, teamId);
        return ResponseEntity.ok(response);
    }

    // 2. CREATE NEW TEAM (POST)
    @Idempotent
    @PostMapping
    public ResponseEntity<Void> createTeam(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @RequestHeader("X-User-Id") Long userId,
            @Valid @RequestBody CreateTeamRequest request
    ) {
        createTeamService.createTeam(
                userId,
                request.description(),
                request.name(),
                request.type()
        );
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    // 3. UPDATE TEAM (PUT)
    @Idempotent
    @PutMapping("/{teamId}")
    public ResponseEntity<Void> updateTeam(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long teamId,
            @RequestHeader("X-User-Id") Long userId,
            @RequestBody UpdateTeamRequest request
    ) {
        updateTeamService.updateTeamService(
                teamId,
                userId,
                request.description(),
                request.type()
        );
        return ResponseEntity.ok().build();
    }

    // 4. DELETE TEAM (DELETE)
    @Idempotent
    @DeleteMapping("/{teamId}")
    public ResponseEntity<Void> deleteTeam(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long teamId,
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-User-Role", required = false) String role
    ) {
        deleteTeamService.deleteTeam(userId, teamId);
        return ResponseEntity.ok().build();
    }
}
