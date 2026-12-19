package com.github.peacockxt.controller;

import com.github.peacockxt.annotation.Idempotent;
import com.github.peacockxt.dto.response.MessageResponse;
import com.github.peacockxt.service.message.CreateMessageService;
import com.github.peacockxt.service.message.DeleteMessageService;
import com.github.peacockxt.service.message.EditMessageService;
import com.github.peacockxt.service.message.ReadMessageService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/channels/{channelId}/messages")
@RequiredArgsConstructor
@Slf4j
public class MessageController {

    private final ReadMessageService readMessageService;
    private final CreateMessageService createMessageService;
    private final EditMessageService editMessageService;
    private final DeleteMessageService deleteMessageService;

    public record CreateMessageRequest(
            @NotBlank(message = "Message content must not be null or blank")
            String content,
            Long replyId
    ) {}

    public record EditMessageRequest(
            @NotBlank(message = "Message content must not be null or blank")
            String content
    ) {}

    @GetMapping
    public ResponseEntity<List<MessageResponse>> readMessages(
            @PathVariable Long channelId,
            @RequestParam(required = false) Long cursorId,
            @RequestHeader(value = "X-User-Id", required = false) Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId
    ) {
        List<MessageResponse> responses = readMessageService.readMessages(channelId, cursorId, userId);
        return ResponseEntity.ok(responses);
    }

    @Idempotent
    @PostMapping
    public ResponseEntity<Void> createMessage(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long channelId,
            @RequestHeader("X-User-Id") Long senderId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @Valid @RequestBody CreateMessageRequest request
    ) {
        createMessageService.createMessage(senderId, request.content(), request.replyId(), channelId);
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    @Idempotent
    @PutMapping("/{messageId}")
    public ResponseEntity<Void> editMessage(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long channelId,
            @PathVariable Long messageId,
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @Valid @RequestBody EditMessageRequest request
    ) {
        editMessageService.editMessage(messageId, request.content(), channelId, userId);
        return ResponseEntity.ok().build();
    }

    @Idempotent
    @DeleteMapping("/{messageId}")
    public ResponseEntity<Void> deleteMessage(
            @RequestHeader("X-Idempotency-Key") String idempotencyKey,
            @PathVariable Long channelId,
            @PathVariable Long messageId,
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId
    ) {
        deleteMessageService.deleteMessage(channelId, messageId, userId);
        return ResponseEntity.ok().build();
    }
}
