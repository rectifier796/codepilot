package com.codepilot.model;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * Code and test artifacts produced by the Developer Agent from a Tech Architect blueprint.
 */
public record DeveloperResponse(
        @NotNull DeveloperStatus status,
        @NotBlank String featureName,
        @NotBlank String summary,
        String outputDirectory,
        @Size(max = 50) List<@Valid GeneratedFile> files,
        @Size(max = 50) List<@Valid GeneratedFile> testFiles,
        @Size(max = 30) List<@NotBlank String> buildAndRunInstructions,
        @Size(max = 50) List<@NotBlank String> implementedRequirements,
        @Size(max = 50) List<@NotBlank String> assumptions,
        @Size(max = 20) List<@NotBlank String> blockerReasons,
        VerificationReport verificationReport
) {

    public DeveloperResponse(
            DeveloperStatus status,
            String featureName,
            String summary,
            String outputDirectory,
            List<GeneratedFile> files,
            List<GeneratedFile> testFiles,
            List<String> buildAndRunInstructions,
            List<String> implementedRequirements,
            List<String> assumptions,
            List<String> blockerReasons
    ) {
        this(
                status,
                featureName,
                summary,
                outputDirectory,
                files,
                testFiles,
                buildAndRunInstructions,
                implementedRequirements,
                assumptions,
                blockerReasons,
                null
        );
    }

    public DeveloperResponse withOutputDirectory(String outputDirectory) {
        return withOutputDirectoryAndReport(outputDirectory, verificationReport);
    }

    public DeveloperResponse withOutputDirectoryAndReport(String outputDirectory, VerificationReport verificationReport) {
        return new DeveloperResponse(
                status,
                featureName,
                summary,
                outputDirectory,
                files,
                testFiles,
                buildAndRunInstructions,
                implementedRequirements,
                assumptions,
                blockerReasons,
                verificationReport
        );
    }

    public record GeneratedFile(
            @NotBlank String path,
            @NotBlank String language,
            @NotBlank String content,
            String purpose
    ) {
    }

    public record VerificationReport(
            boolean buildAttempted,
            boolean buildSucceeded,
            int buildErrorCount,
            List<String> buildErrors,
            boolean testsAttempted,
            boolean testsSucceeded,
            int totalTests,
            int passedTests,
            int failedTests,
            int errorTests,
            int skippedTests,
            List<String> failedTestDetails,
            boolean staticAnalysisAttempted,
            boolean staticAnalysisSucceeded,
            List<String> staticAnalysisSummary,
            List<String> executedTools
    ) {
    }
}
