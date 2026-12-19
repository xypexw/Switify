package com.github.peacockxt.dto.request.createrequest;

import jakarta.validation.constraints.NotNull;

public record CreatePrivateSessionRequest(
        @NotNull(message = "Target user ID is required")
        Long targetUserId
) {}