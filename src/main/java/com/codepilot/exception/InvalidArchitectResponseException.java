package com.codepilot.exception;

/**
 * Thrown when the Tech Architect Agent receives an incomplete or invalid {@code ArchitectResponse} from the LLM.
 */
public class InvalidArchitectResponseException extends RuntimeException {

    public InvalidArchitectResponseException(String message) {
        super(message);
    }
}
