package com.codepilot.exception;

/**
 * Thrown when a user attempts to access a GitHub repository or workspace they are not authorized for.
 */
public class GitHubAuthorizationException extends RuntimeException {

    public GitHubAuthorizationException(String message) {
        super(message);
    }
}
