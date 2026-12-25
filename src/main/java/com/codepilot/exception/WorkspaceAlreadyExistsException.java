package com.codepilot.exception;

/**
 * Thrown when attempting to create a workspace directory that already exists.
 */
public class WorkspaceAlreadyExistsException extends RuntimeException {

    public WorkspaceAlreadyExistsException(String message) {
        super(message);
    }
}
