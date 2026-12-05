package com.contentanalytics.exception;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ErrorResponse {

    private LocalDateTime timestamp;
    private int status;
    /**
     * Stable machine-readable reason for clients that need to branch on the failure
     * (for example {@code EMAIL_NOT_VERIFIED} to show a resend button). Optional.
     */
    private String code;
    private String message;
    /**
     * Only set on {@code EMAIL_NOT_VERIFIED}, after the password has already been
     * verified, so the client can resend the verification link without asking again.
     */
    private String email;
    private Map<String, String> errors; // For validation errors
    private String path;

}
