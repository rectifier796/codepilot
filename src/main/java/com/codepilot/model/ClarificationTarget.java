package com.codepilot.model;

/**
 * Identifies who should answer a clarification request raised by the Tech Architect Agent.
 */
public enum ClarificationTarget {
    /** Missing product/business rule or spec detail that the PM Agent can refine automatically. */
    PM,
    /** Ambiguous business intent, conflicting requirement, or human decision that only the user can answer. */
    USER
}
