package com.codepilot.model;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request payload for executing the full CodePilot LangGraph4j pipeline.
 */
public record PipelineRequest(
        @NotBlank(message = "Workspace ID cannot be empty.")
        @Size(max = 100, message = "Workspace ID exceeds maximum allowed length of 100 characters.")
        String workspaceId,
        @NotBlank(message = "Requirement cannot be empty.")
        @Size(max = 10000, message = "Requirement exceeds maximum allowed length of 10000 characters.")
        String requirement,
        @Min(value = 0, message = "maxFixAttempts cannot be negative.")
        @Max(value = 3, message = "maxFixAttempts cannot exceed 3.")
        Integer maxFixAttempts
) {
    public static final int DEFAULT_MAX_FIX_ATTEMPTS = 1;

    public int resolvedMaxFixAttempts() {
        return maxFixAttempts != null ? maxFixAttempts : DEFAULT_MAX_FIX_ATTEMPTS;
    }
}
