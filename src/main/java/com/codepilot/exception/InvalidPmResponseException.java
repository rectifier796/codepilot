package com.codepilot.exception;

/**
 * Thrown when the PM Agent receives an incomplete or invalid {@code PmResponse} from the LLM.
 */
public class InvalidPmResponseException extends RuntimeException {

    public InvalidPmResponseException(String message) {
        super(message);
    }
}
