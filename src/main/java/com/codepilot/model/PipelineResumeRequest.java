package com.codepilot.model;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request payload for resuming a paused CodePilot pipeline with the user's clarification answer.
 */
public record PipelineResumeRequest(
        @NotBlank(message = "runId cannot be empty.")
        String runId,
        @NotBlank(message = "Clarification answer cannot be empty.")
        @Size(max = 10000, message = "Clarification answer exceeds maximum allowed length of 10000 characters.")
        String answer
) {
}
