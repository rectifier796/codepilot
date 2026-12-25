package com.codepilot.exception;

/**
 * Thrown when GitHub App authentication, installation token exchange, or API operations fail.
 */
public class GitHubAppException extends RuntimeException {

    public GitHubAppException(String message) {
        super(message);
    }

    public GitHubAppException(String message, Throwable cause) {
        super(message, cause);
    }
}
