package com.codepilot.exception;

/**
 * Thrown when cloning a Git repository into a workspace fails.
 */
public class GitCloneException extends RuntimeException {

    public GitCloneException(String message) {
        super(message);
    }

    public GitCloneException(String message, Throwable cause) {
        super(message, cause);
    }
}
