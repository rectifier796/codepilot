package com.codepilot.exception;

/**
 * Thrown when the Tester Agent returns an invalid, inconsistent, or unparseable response.
 */
public class InvalidTesterResponseException extends RuntimeException {

    public InvalidTesterResponseException(String message) {
        super(message);
    }
}
