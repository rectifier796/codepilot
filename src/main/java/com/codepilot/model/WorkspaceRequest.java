package com.codepilot.model;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Request payload for creating a workspace directory, optionally populated by cloning a Git repository.
 */
public record WorkspaceRequest(
        @NotBlank(message = "Workspace name cannot be empty.")
        @Size(max = 100, message = "Workspace name exceeds maximum allowed length of 100 characters.")
        @Pattern(
                regexp = "^[A-Za-z0-9][A-Za-z0-9._-]*$",
                message = "Workspace name must start with a letter or digit and contain only letters, digits, '.', '_', or '-'."
        )
        String name,
        @Size(max = 2048, message = "Git URL exceeds maximum allowed length of 2048 characters.")
        String gitUrl
) {
}
