package com.github.peacockxt.dto.request.updaterequest;

import jakarta.validation.constraints.NotBlank;

public record UpdateCommentRequest(
        @NotBlank(message = "Comment content must not be blank")
        String content
) {}