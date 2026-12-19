package com.github.peacockxt.controller;

import com.github.peacockxt.dto.request.BatchDownloadRequest;
import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.service.storage.PrivateStorageService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/private-storage")
@RequiredArgsConstructor
public class PrivateStorageController {

    private final PrivateStorageService privateStorageService;

    public record PrivateUploadPolicyRequest(
            @NotBlank(message = "Upload type is required")
            String type,
            @NotBlank(message = "fileName is required")
            String fileName,
            @NotBlank(message = "contentType is required")
            String contentType,
            Long channelId,
            Long sessionId,
            Long postId,
            Long replyToId,
            String caption
    ) {}

    @PostMapping("/upload-policy")
    public ResponseEntity<UploadPolicyResponse> getUploadPolicy(
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @Valid @RequestBody PrivateUploadPolicyRequest request
    ) {
        UploadPolicyResponse policyData = privateStorageService.createUploadPolicy(
                userId,
                membershipId,
                request.type(),
                request.fileName(),
                request.contentType(),
                request.channelId(),
                request.sessionId(),
                request.postId(),
                request.replyToId(),
                request.caption()
        );
        return ResponseEntity.ok(policyData);
    }

    @GetMapping("/download-url")
    public ResponseEntity<Map<String, String>> getDownloadUrl(
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @RequestParam String objectName
    ) {
        String downloadUrl = privateStorageService.getDownloadUrl(userId, objectName);
        return ResponseEntity.ok(Map.of("url", downloadUrl));
    }

    @PostMapping("/batch-download-urls")
    public ResponseEntity<Map<String, String>> getBatchDownloadUrls(
            @RequestHeader("X-User-Id") Long userId,
            @RequestHeader(value = "X-Membership-Id", required = false) Long membershipId,
            @Valid @RequestBody BatchDownloadRequest request
    ) {
        Map<String, String> response = privateStorageService.getBatchDownloadUrls(userId, request.getObjectNames());
        return ResponseEntity.ok(response);
    }
}
