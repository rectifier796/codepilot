package com.codepilot.exception;

/**
 * Thrown when the Developer Agent receives an incomplete or invalid {@code DeveloperResponse} from the LLM.
 */
public class InvalidDeveloperResponseException extends RuntimeException {

    public InvalidDeveloperResponseException(String message) {
        super(message);
    }
}
