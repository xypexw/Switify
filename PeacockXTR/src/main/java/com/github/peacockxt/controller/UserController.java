package com.github.peacockxt.controller;

import com.github.peacockxt.dto.response.UserResponse;
import com.github.peacockxt.service.user.ReadUserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/users")
@RequiredArgsConstructor
@Slf4j
public class UserController {

    private final ReadUserService readUserService;

    // 1. READ SINGLE USER PROFILE (GET)
    @GetMapping("/{userId}")
    public ResponseEntity<UserResponse> getUserById(
            @RequestHeader(value = "X-User-Id", required = false) Long requesterId,
            @PathVariable Long userId
    ) {
        long startTime = System.currentTimeMillis();
        UserResponse response = readUserService.getUserById(requesterId, userId);
        log.debug("Read single user completed in {} ms", System.currentTimeMillis() - startTime);
        return ResponseEntity.ok(response);
    }

    // 2. READ USERS LIST VIA BULK API (GET)
    @GetMapping
    public ResponseEntity<List<UserResponse>> getUsers(
            @RequestHeader(value = "X-User-Id", required = false) Long requesterId,
            @RequestParam List<Long> userIds
    ) {
        long startTime = System.currentTimeMillis();
        List<UserResponse> responses = readUserService.getUsersByIds(requesterId, userIds);
        log.debug("Read bulk users completed in {} ms", System.currentTimeMillis() - startTime);
        return ResponseEntity.ok(responses);
    }
}
