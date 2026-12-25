package com.codepilot.model;

/**
 * Response returned after creating a workspace directory.
 */
public record WorkspaceResponse(
        String name,
        String path,
        String gitUrl,
        boolean cloned
) {
}
