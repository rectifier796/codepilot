package com.codepilot.exception;

/**
 * Thrown when a requested workspace directory does not exist under the configured root path.
 */
public class WorkspaceNotFoundException extends RuntimeException {

    public WorkspaceNotFoundException(String message) {
        super(message);
    }
}
