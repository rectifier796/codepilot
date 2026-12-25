package com.codepilot.model;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record PmRequest(
        @NotBlank(message = "Requirement cannot be empty.")
        @Size(max = 10000, message = "Requirement exceeds maximum allowed length of 10000 characters.")
        String requirement,
        @NotBlank(message = "Workspace ID cannot be empty.")
        @Size(max = 100, message = "Workspace ID exceeds maximum allowed length of 100 characters.")
        String workspaceId
) {
}
