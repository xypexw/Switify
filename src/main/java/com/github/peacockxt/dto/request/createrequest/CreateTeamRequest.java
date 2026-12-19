package com.github.peacockxt.dto.request.createrequest;

import jakarta.validation.constraints.NotBlank;

public record CreateTeamRequest(
        String description,
        @NotBlank(message = "Team name must not be blank")
        String name,
        String type
) {}