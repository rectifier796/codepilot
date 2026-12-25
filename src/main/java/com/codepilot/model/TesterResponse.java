package com.codepilot.model;

import com.codepilot.model.DeveloperResponse.VerificationReport;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * Independent test design, coverage review, added tests, and failure analysis produced by the Tester Agent.
 */
public record TesterResponse(
        @NotNull TesterStatus status,
        @NotBlank String featureName,
        @NotBlank String summary,
        String workspaceDirectory,
        @Size(max = 100) List<@Valid TestCaseSpec> independentTestCases,
        @Size(max = 50) List<@NotBlank String> existingTestsReviewed,
        @Size(max = 50) List<@NotBlank String> missingCoverageIdentified,
        @Size(max = 50) List<@Valid AddedTestFile> addedOrUpdatedTestFiles,
        @Size(max = 50) List<@Valid FailureReport> failureReports,
        @Size(max = 20) List<@NotBlank String> blockerReasons,
        VerificationReport testExecutionReport
) {

    public TesterResponse withWorkspaceAndReport(String workspaceDirectory, VerificationReport testExecutionReport) {
        return new TesterResponse(
                status,
                featureName,
                summary,
                workspaceDirectory,
                independentTestCases,
                existingTestsReviewed,
                missingCoverageIdentified,
                addedOrUpdatedTestFiles,
                failureReports,
                blockerReasons,
                testExecutionReport
        );
    }

    public record TestCaseSpec(
            @NotBlank String id,
            @NotBlank String requirementRef,
            @NotBlank String scenario,
            @NotBlank String type,
            @NotBlank String expectedOutcome
    ) {
    }

    public record AddedTestFile(
            @NotBlank String path,
            List<@NotBlank String> coveredScenarios,
            String purpose
    ) {
    }

    public record FailureReport(
            @NotBlank String testName,
            @NotBlank String suspectedLocation,
            @NotBlank String rootCause,
            @NotBlank String suggestedFix,
            String relatedRequirement
    ) {
    }
}
