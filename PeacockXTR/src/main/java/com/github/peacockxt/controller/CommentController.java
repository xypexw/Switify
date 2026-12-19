package com.github.peacockxt.controller;

import com.github.peacockxt.annotation.Idempotent;
import com.github.peacockxt.dto.request.createrequest.CreateCommentRequest;
import com.github.peacockxt.dto.request.updaterequest.UpdateCommentRequest;
import com.github.peacockxt.dto.response.CommentResponse;
import com.github.peacockxt.service.comment.CreateCommentService;
import com.github.peacockxt.service.comment.DeleteCommentService;
import com.github.peacockxt.service.comment.ReadCommentService;
import com.github.peacockxt.service.comment.UpdateCommentService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/posts/{postId}/comments")
@RequiredArgsConstructor
@Slf4j
public class CommentController {

    private final ReadCommentService readCommentService;
    private final CreateCommentService createCommentService;
    private final UpdateCommentService updateCommentService;
    private final DeleteCommentService deleteCommentService;

    @GetMapping
    public ResponseEntity<List<CommentResponse>> readComments(
            @PathVariable Long postId,
            @RequestParam(required = false) Long cursorId,
            @RequestHeader(value = "X-Team-Id", required = false) Long teamId,
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId
    ) {
        List<CommentResponse> responses = readCommentService.readComment(postId, teamId, userId, cursorId);
        return ResponseEntity.ok(responses);
    }

    @Idempotent
    @PostMapping
    public ResponseEntity<Void> createComment(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long postId,
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @Valid @RequestBody CreateCommentRequest request
    ) {
        createCommentService.createComment(userId, postId, request.content(), request.replyToId());
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    @Idempotent
    @PutMapping("/{commentId}")
    public ResponseEntity<Void> updateComment(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long postId,
            @PathVariable Long commentId,
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @Valid @RequestBody UpdateCommentRequest request
    ) {
        updateCommentService.updateComment(userId, commentId, request.content(), postId);
        return ResponseEntity.ok().build();
    }

    @Idempotent
    @DeleteMapping("/{commentId}")
    public ResponseEntity<Void> deleteComment(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long postId,
            @PathVariable Long commentId,
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId
    ) {
        deleteCommentService.deleteComment(userId, postId, commentId);
        return ResponseEntity.ok().build();
    }
}
