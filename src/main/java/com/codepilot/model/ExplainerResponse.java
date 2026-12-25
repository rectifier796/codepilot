package com.codepilot.model;

import java.util.List;

/**
 * Structured read-only explanation returned by the Explainer Agent for questions about the workspace codebase.
 */
public record ExplainerResponse(
        String title,
        String answer,
        List<String> keyFiles,
        List<String> followUpQuestions
) {
}
