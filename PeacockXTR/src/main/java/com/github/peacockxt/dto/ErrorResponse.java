package com.github.peacockxt.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import org.slf4j.MDC;

@Data
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ErrorResponse {
    private String error;
    private String message;
    private String traceId;

    public ErrorResponse(String error, String message) {
        this(error, message, MDC.get("traceId"));
    }

    public static ErrorResponse of(String error, String message) {
        return new ErrorResponse(error, message, MDC.get("traceId"));
    }
}
