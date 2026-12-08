package com.github.peacockxt.controller;

import com.github.peacockxt.annotation.Idempotent;
import com.github.peacockxt.dto.request.createrequest.CreateEventRequest;
import com.github.peacockxt.dto.response.EventResponse;
import com.github.peacockxt.service.event.CreateEventService;
import com.github.peacockxt.service.event.DeleteEventService;
import com.github.peacockxt.service.event.ReadEventService;
import lombok.RequiredArgsConstructor;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/teams/{teamId}/events")
@RequiredArgsConstructor
public class EventController {

    private final ReadEventService readEventService;
    private final CreateEventService createEventService;
    private final DeleteEventService deleteEventService;

    // 1. READ EVENTS LIST (GET)
    @GetMapping
    public ResponseEntity<List<EventResponse>> readEvents(
            @PathVariable Long teamId,
            @RequestParam(required = false) Long cursorId,
            // Optional identity & membership headers so the service can validate and return a clean HTTP 400
            @RequestHeader(value = "X-User-Id", required = false) Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId
    ) {
        List<EventResponse> events = readEventService.readEvent(teamId, cursorId, userId, membershipId);
        return ResponseEntity.ok(events);
    }

    // 2. CREATE EVENT (POST)
    @Idempotent
    @PostMapping
    public ResponseEntity<Void> createEvent(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long teamId,
            @RequestHeader(value = "X-User-Id", required = false) Long userId,
            // Accept X-Membership-Id alongside X-User-Id to leverage MembershipProvider cache
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @RequestBody CreateEventRequest request
    ) {
        createEventService.createEvent(
                request.title(),
                request.content(),
                userId,
                membershipId,
                request.startTime(),
                request.endTime(),
                teamId
        );
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    // 3. DELETE EVENT (DELETE)
    @Idempotent
    @DeleteMapping("/{eventId}")
    public ResponseEntity<Void> deleteEvent(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long teamId,
            @PathVariable Long eventId,
            @RequestHeader(value = "X-User-Id", required = false) Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId
    ) {
        // Forward caller identity and membership to the service for authorization checks
        deleteEventService.deleteEvent(teamId, eventId, userId, membershipId);
        return ResponseEntity.ok().build();
    }
}