package com.codepilot.exception;

import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIServiceException;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException ex) {
        FieldError fieldError = ex.getBindingResult().getFieldError();
        String message = fieldError != null && fieldError.getDefaultMessage() != null
                ? fieldError.getDefaultMessage()
                : "Request validation failed.";
        return build(HttpStatus.BAD_REQUEST, "INVALID_INPUT", message);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ErrorResponse> handleMissingParam(MissingServletRequestParameterException ex) {
        return build(
                HttpStatus.BAD_REQUEST,
                "INVALID_INPUT",
                "Required request parameter '" + ex.getParameterName() + "' is missing.");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorResponse> handleBadInput(IllegalArgumentException ex) {
        return build(HttpStatus.BAD_REQUEST, "INVALID_INPUT", ex.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleMalformedJson(HttpMessageNotReadableException ex) {
        return build(HttpStatus.BAD_REQUEST, "MALFORMED_JSON", "Request body must be valid JSON.");
    }

    @ExceptionHandler({
            InvalidPmResponseException.class,
            InvalidArchitectResponseException.class,
            InvalidDeveloperResponseException.class,
            InvalidTesterResponseException.class,
            JacksonException.class
    })
    public ResponseEntity<ErrorResponse> handleInvalidAgentOutput(RuntimeException ex) {
        return build(HttpStatus.BAD_GATEWAY, "INVALID_AGENT_RESPONSE", ex.getMessage());
    }

    @ExceptionHandler(OpenAIServiceException.class)
    public ResponseEntity<ErrorResponse> handleOpenAiServiceError(OpenAIServiceException ex) {
        return build(
                HttpStatus.BAD_GATEWAY,
                "LLM_PROVIDER_ERROR",
                "OpenAI API returned HTTP " + ex.statusCode() + ": " + ex.getMessage());
    }

    @ExceptionHandler(WorkspaceNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleWorkspaceNotFound(WorkspaceNotFoundException ex) {
        return build(HttpStatus.NOT_FOUND, "WORKSPACE_NOT_FOUND", ex.getMessage());
    }

    @ExceptionHandler(WorkspaceAlreadyExistsException.class)
    public ResponseEntity<ErrorResponse> handleWorkspaceAlreadyExists(WorkspaceAlreadyExistsException ex) {
        return build(HttpStatus.CONFLICT, "WORKSPACE_ALREADY_EXISTS", ex.getMessage());
    }

    @ExceptionHandler(GitCloneException.class)
    public ResponseEntity<ErrorResponse> handleGitCloneFailure(GitCloneException ex) {
        return build(HttpStatus.BAD_GATEWAY, "GIT_CLONE_FAILED", ex.getMessage());
    }

    @ExceptionHandler(GitHubAuthorizationException.class)
    public ResponseEntity<ErrorResponse> handleGitHubForbidden(GitHubAuthorizationException ex) {
        return build(HttpStatus.FORBIDDEN, "GITHUB_ACCESS_DENIED", ex.getMessage());
    }

    @ExceptionHandler(GitHubAppException.class)
    public ResponseEntity<ErrorResponse> handleGitHubAppFailure(GitHubAppException ex) {
        return build(HttpStatus.BAD_GATEWAY, "GITHUB_APP_ERROR", ex.getMessage());
    }

    @ExceptionHandler({OpenAIException.class, RestClientException.class})
    public ResponseEntity<ErrorResponse> handleLlmClientFailure(Exception ex) {
        return build(HttpStatus.BAD_GATEWAY, "LLM_CALL_FAILED", "Failed to communicate with the LLM provider.");
    }

    private static ResponseEntity<ErrorResponse> build(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status)
                .body(new ErrorResponse(Instant.now(), status.value(), code, message));
    }

    public record ErrorResponse(Instant timestamp, int status, String error, String message) {
    }
}
