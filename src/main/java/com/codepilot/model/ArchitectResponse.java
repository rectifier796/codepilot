package com.codepilot.model;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * Technical architecture blueprint produced by the Tech Architect Agent
 * for implementation by the downstream Developer Agent.
 */
public record ArchitectResponse(
        @NotNull ArchitectStatus status,
        @NotBlank String featureName,
        @NotBlank String architectureSummary,
        @Size(max = 30) List<@NotBlank String> techStack,
        @Size(max = 50) List<@Valid ComponentDesign> components,
        @Size(max = 50) List<@Valid ApiContract> apiContracts,
        @Size(max = 50) List<@Valid DataModel> dataModels,
        @Size(max = 50) List<@Valid TechnicalDecision> technicalDecisions,
        @Size(max = 50) List<@NotBlank String> implementationPlan,
        @Size(max = 50) List<@NotBlank String> testingStrategy,
        @Size(max = 50) List<@NotBlank String> risksAndMitigations,
        ClarificationTarget clarificationTarget,
        @Size(max = 20) List<@NotBlank String> clarificationQuestions
) {

    public ArchitectResponse(
            ArchitectStatus status,
            String featureName,
            String architectureSummary,
            List<String> techStack,
            List<ComponentDesign> components,
            List<ApiContract> apiContracts,
            List<DataModel> dataModels,
            List<TechnicalDecision> technicalDecisions,
            List<String> implementationPlan,
            List<String> testingStrategy,
            List<String> risksAndMitigations
    ) {
        this(
                status,
                featureName,
                architectureSummary,
                techStack,
                components,
                apiContracts,
                dataModels,
                technicalDecisions,
                implementationPlan,
                testingStrategy,
                risksAndMitigations,
                null,
                List.of()
        );
    }

    public record ComponentDesign(
            @NotBlank String name,
            String type,
            @NotBlank String responsibility,
            List<@NotBlank String> dependencies
    ) {
    }

    public record ApiContract(
            @NotBlank String method,
            @NotBlank String path,
            @NotBlank String requestSummary,
            @NotBlank String responseSummary
    ) {
    }

    public record DataModel(
            @NotBlank String name,
            @Size(max = 50) List<@NotBlank String> fields,
            String notes
    ) {
    }

    public record TechnicalDecision(
            @NotBlank String decision,
            @NotBlank String rationale,
            String tradeOffs
    ) {
    }
}
