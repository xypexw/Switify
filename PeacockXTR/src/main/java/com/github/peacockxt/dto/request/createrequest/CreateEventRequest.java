package com.github.peacockxt.dto.request.createrequest;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.time.LocalDateTime;

public record CreateEventRequest(
        @NotBlank(message = "Event title must not be blank")
        String title,
        String content,
        @NotNull(message = "Event startTime and endTime are required")
        LocalDateTime startTime,
        @NotNull(message = "Event startTime and endTime are required")
        LocalDateTime endTime
) {
    @JsonIgnore
    @AssertTrue(message = "Event endTime must be after startTime")
    public boolean isEndTimeAfterStartTime() {
        if (startTime == null || endTime == null) {
            return true;
        }
        return endTime.isAfter(startTime);
    }
}