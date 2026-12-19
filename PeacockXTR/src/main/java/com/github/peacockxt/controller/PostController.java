package com.github.peacockxt.controller;

import com.github.peacockxt.annotation.Idempotent;
import com.github.peacockxt.dto.response.PostResponse;
import com.github.peacockxt.service.post.CreatePostService;
import com.github.peacockxt.service.post.DeletePostService;
import com.github.peacockxt.service.post.ReadPostService;
import com.github.peacockxt.service.post.UpdatePostService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/teams/{teamId}/posts")
@RequiredArgsConstructor
@Slf4j
public class PostController {

    private final ReadPostService readPostService;
    private final CreatePostService createPostService;
    private final UpdatePostService updatePostService;
    private final DeletePostService deletePostService;

    public record CreatePostRequest(
            @NotBlank(message = "Post title must not be blank")
            String title,
            String description
    ) {}

    public record UpdatePostRequest(
            @NotBlank(message = "Post title must not be blank")
            String title,
            String description
    ) {}

    @GetMapping
    public ResponseEntity<List<PostResponse>> getPosts(
            @PathVariable Long teamId,
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @RequestParam(required = false) Long cursorPostId
    ) {
        List<PostResponse> responses = readPostService.getPosts(userId, teamId, cursorPostId);
        return ResponseEntity.ok(responses);
    }

    @GetMapping("/{postId}")
    public ResponseEntity<PostResponse> getPostDetail(
            @PathVariable Long teamId,
            @PathVariable Long postId,
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId
    ) {
        PostResponse response = readPostService.getPostDetail(userId, teamId, postId);
        return ResponseEntity.ok(response);
    }

    @Idempotent
    @PostMapping
    public ResponseEntity<Void> createPost(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long teamId,
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @Valid @RequestBody CreatePostRequest request
    ) {
        createPostService.createPost(userId, teamId, request.title(), request.description());
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    @Idempotent
    @PutMapping("/{postId}")
    public ResponseEntity<Void> updatePost(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long teamId,
            @PathVariable Long postId,
            @RequestHeader("X-User-Id") Long updaterId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @Valid @RequestBody UpdatePostRequest request
    ) {
        updatePostService.updatePost(postId, updaterId, request.title(), request.description(), teamId);
        return ResponseEntity.ok().build();
    }

    @Idempotent
    @DeleteMapping("/{postId}")
    public ResponseEntity<Void> deletePost(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long teamId,
            @PathVariable Long postId,
            @RequestHeader("X-User-Id") Long updaterId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId
    ) {
        deletePostService.deletePost(postId, updaterId, teamId);
        return ResponseEntity.ok().build();
    }
}
