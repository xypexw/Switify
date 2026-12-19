package com.github.peacockxt.dto.request.createrequest;

import jakarta.validation.constraints.NotBlank;

public record CreateDirectMessageRequest(
        @NotBlank(message = "Message content must not be blank")
        String content,
        Long replyToId
) {}