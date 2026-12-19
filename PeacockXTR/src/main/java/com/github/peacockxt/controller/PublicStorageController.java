package com.github.peacockxt.controller;

import com.github.peacockxt.dto.response.UploadPolicyResponse;
import com.github.peacockxt.service.storage.PublicStorageService;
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
@RequestMapping("/api/v1/public-storage")
@RequiredArgsConstructor
public class PublicStorageController {

    private final PublicStorageService publicStorageService;

    public record PublicUploadPolicyRequest(
            @NotBlank(message = "Upload type is required")
            String type,
            Long teamId,
            String emojiName
    ) {}

    @PostMapping("/upload-policy")
    public ResponseEntity<UploadPolicyResponse> getUploadPolicy(
            @RequestHeader("X-User-Id") Long userId,
            @Valid @RequestBody PublicUploadPolicyRequest request
    ) {
        UploadPolicyResponse policyData = publicStorageService.createUploadPolicy(
                userId,
                request.type(),
                request.teamId(),
                request.emojiName()
        );
        return ResponseEntity.ok(policyData);
    }

    @GetMapping("/download-url")
    public ResponseEntity<Map<String, String>> getDownloadUrl(@RequestParam String objectName) {
        String downloadUrl = publicStorageService.getDownloadUrl(objectName);
        return ResponseEntity.ok(Map.of("url", downloadUrl));
    }
}
