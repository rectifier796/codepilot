package com.codepilot.service;

import com.codepilot.graph.PipelineEventBus;
import java.util.function.Consumer;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;

/**
 * Retries LLM agent calls internally when the model returns malformed JSON or fails
 * structural/logical response validation, passing the exact error back so the model
 * can self-correct without surfacing transient LLM mistakes to the user.
 */
final class LlmValidationRetry {

    private static final Logger LOG = LoggerFactory.getLogger(LlmValidationRetry.class);

    private LlmValidationRetry() {
    }

    static <T> T execute(
            String agentName,
            int maxRetries,
            Class<? extends RuntimeException> validationExceptionType,
            Function<String, T> modelCall,
            Consumer<T> validator,
            Function<String, RuntimeException> malformedJsonExceptionFactory) {
        String feedback = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                T response = modelCall.apply(feedback);
                validator.accept(response);
                return response;
            } catch (JacksonException ex) {
                String msg = ex.getOriginalMessage() != null ? ex.getOriginalMessage() : ex.getMessage();
                if (attempt == maxRetries) {
                    throw malformedJsonExceptionFactory.apply(
                            agentName + " returned malformed JSON after retries: " + msg);
                }
                feedback = "Your previous response was malformed JSON (" + msg
                        + "). Return strictly valid JSON matching the requested schema.";
                logAndEmit(agentName, attempt + 1, maxRetries, "malformed JSON: " + msg);
            } catch (RuntimeException ex) {
                if (!validationExceptionType.isInstance(ex) || attempt == maxRetries) {
                    throw ex;
                }
                feedback = "Your previous response failed validation: " + ex.getMessage()
                        + " Fix this issue strictly while keeping all valid details and return only the corrected JSON.";
                logAndEmit(agentName, attempt + 1, maxRetries, ex.getMessage());
            }
        }
        throw new IllegalStateException("Unreachable validation retry state for " + agentName);
    }

    static String formatFeedbackBlock(String validationFeedback) {
        if (validationFeedback == null || validationFeedback.isBlank()) {
            return "";
        }
        return "\n\n<validation_error_to_fix>\n" + validationFeedback.trim()
                + "\n</validation_error_to_fix>\n";
    }

    private static void logAndEmit(String agentName, int retryNumber, int maxRetries, String reason) {
        String summary = reason == null ? "invalid response" : reason.replaceAll("\\R+", " ").trim();
        if (summary.length() > 140) {
            summary = summary.substring(0, 140) + "...";
        }
        LOG.warn("[{}] Self-correcting output (retry {}/{}): {}", agentName, retryNumber, maxRetries, summary);
        PipelineEventBus.emitTool("auto_retry", "Fixing output (" + retryNumber + "/" + maxRetries + "): " + summary);
    }
}
