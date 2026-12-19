package com.github.peacockxt.dto.request.updaterequest;

import jakarta.validation.constraints.NotBlank;

public record UpdateMembershipRequest(
        @NotBlank(message = "Role must not be blank")
        String role
) {}