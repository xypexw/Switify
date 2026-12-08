package com.github.peacockxt.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.*;

import java.time.LocalDateTime;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class UserResponse {
    private Long userId;
    private String userName;
    private String firstName;
    private String lastName;
    private String fullName;
    private String email;
    private String status;
    private String avatarUrl;
    private String bio;
    private LocalDateTime createAt;
    private boolean online;
}