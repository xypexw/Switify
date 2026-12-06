package com.github.peacockxt.infrastructure.cache.models;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CacheEvent {
    private Long eventId;
    private String title;
    private String content;
    private String status;
    private Long createBy;
    private LocalDateTime createAt;
    private LocalDateTime startTime;
    private LocalDateTime endTime;
    private Long teamId;
}
