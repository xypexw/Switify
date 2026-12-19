package com.github.peacockxt.dto.request.createrequest;

import jakarta.validation.constraints.NotBlank;

public record CreateCommentRequest(
        @NotBlank(message = "Comment content must not be blank")
        String content,
        Long replyToId
) {}