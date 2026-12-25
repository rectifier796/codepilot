package com.codepilot.model;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * Refined requirement output from the PM Agent, structured for the Tech Architect Agent.
 */
public record PmResponse(
        @NotNull PmStatus status,
        @NotBlank String featureName,
        @NotBlank String summary,
        @Size(max = 50) List<@NotBlank String> businessGoals,
        @Size(max = 50) List<@Valid FunctionalRequirement> functionalRequirements,
        @Size(max = 50) List<@NotBlank String> nonFunctionalRequirements,
        @Size(max = 50) List<@NotBlank String> acceptanceCriteria,
        @Size(max = 50) List<@NotBlank String> edgeCases,
        @Size(max = 50) List<@NotBlank String> assumptions,
        @Size(max = 50) List<@NotBlank String> outOfScope,
        @Size(max = 50) List<@NotBlank String> clarificationQuestions
) {

    public record FunctionalRequirement(
            @NotBlank String id,
            @NotBlank String description,
            @NotNull RequirementPriority priority
    ) {
    }
}
