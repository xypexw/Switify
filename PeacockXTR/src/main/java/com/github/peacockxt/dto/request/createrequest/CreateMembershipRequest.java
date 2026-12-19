package com.github.peacockxt.dto.request.createrequest;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record CreateMembershipRequest(
        @NotNull(message = "Target user ID is required")
        Long targetUserId,
        @NotBlank(message = "Role must not be blank")
        String role
) {}