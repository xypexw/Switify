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
            // [FIX BUG 1] Bổ sung header định danh & membership (required = false để Service ném 400 sạch sẽ)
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
            // [FIX BUG 3] Nhận thêm X-Membership-Id giống luồng Comment/Message để dùng cache MembershipProvider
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
        // [FIX BUG 6] Truyền userId và membershipId xuống thay vì bỏ lơ như trước
        deleteEventService.deleteEvent(teamId, eventId, userId, membershipId);
        return ResponseEntity.ok().build();
    }
}