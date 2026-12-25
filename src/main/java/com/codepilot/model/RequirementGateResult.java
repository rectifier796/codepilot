package com.codepilot.model;

/**
 * Result of validating a user's requirement before running the multi-agent pipeline.
 */
public record RequirementGateResult(
        Verdict verdict,
        Category category,
        double confidence,
        String reason,
        String suggestion
) {
    public boolean isAllowed() {
        return verdict == Verdict.VALID_REQUIREMENT || verdict == Verdict.NEEDS_CLARIFICATION;
    }

    public static RequirementGateResult allow(Category category, String reason) {
        return new RequirementGateResult(Verdict.VALID_REQUIREMENT, category, 1.0, reason, "");
    }

    public static RequirementGateResult reject(Verdict verdict, Category category, String reason, String suggestion) {
        return new RequirementGateResult(verdict, category, 1.0, reason, suggestion);
    }

    public enum Verdict {
        VALID_REQUIREMENT,
        NEEDS_CLARIFICATION,
        OFF_TOPIC,
        UNSAFE
    }

    public enum Category {
        FEATURE,
        BUG_FIX,
        REFACTOR,
        TEST,
        DOCS,
        GENERAL_QA,
        CHITCHAT,
        PROMPT_INJECTION,
        SPAM
    }
}
