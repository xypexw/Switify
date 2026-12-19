package com.github.peacockxt.dto.request.updaterequest;

import jakarta.validation.constraints.NotBlank;

public record UpdateDirectMessageRequest(
        @NotBlank(message = "Message content must not be blank")
        String content
) {}