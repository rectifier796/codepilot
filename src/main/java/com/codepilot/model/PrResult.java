package com.codepilot.model;

/**
 * Result returned by {@link com.codepilot.service.PrManagementService} after creating
 * (or safely skipping/failing) a GitHub Pull Request for a verified pipeline run.
 */
public record PrResult(
        boolean created,
        String status,
        String branchName,
        String baseBranch,
        String commitSha,
        Integer prNumber,
        String prUrl,
        String title,
        String description,
        String message
) {
    public static PrResult skipped(String message) {
        return new PrResult(false, "SKIPPED", null, null, null, null, null, null, null, message);
    }

    public static PrResult failed(String branchName, String baseBranch, String commitSha, String message) {
        return new PrResult(false, "FAILED", branchName, baseBranch, commitSha, null, null, null, null, message);
    }
}
