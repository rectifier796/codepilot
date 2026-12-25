package com.codepilot.model;

/**
 * Overall terminal outcome of a LangGraph4j CodePilot pipeline execution.
 */
public enum PipelineStatus {
    COMPLETED,
    NEEDS_CLARIFICATION,
    REJECTED,
    BLOCKED,
    FAILED_VERIFICATION
}
