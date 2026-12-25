package com.codepilot.model;

import java.util.List;

/**
 * Result returned after executing (or pausing for clarification in) the CodePilot LangGraph4j workflow.
 */
public record PipelineResponse(
        String runId,
        PipelineStatus pipelineStatus,
        String workspaceId,
        PmResponse pmResponse,
        ArchitectResponse architectResponse,
        DeveloperResponse developerResponse,
        TesterResponse testerResponse,
        PrResult prResult,
        int fixAttempts,
        String stopReason,
        String clarificationSource,
        List<String> clarificationQuestions,
        List<String> executionTrace
) {
    public PipelineResponse(
            PipelineStatus pipelineStatus,
            String workspaceId,
            PmResponse pmResponse,
            ArchitectResponse architectResponse,
            DeveloperResponse developerResponse,
            int fixAttempts,
            String stopReason,
            List<String> executionTrace
    ) {
        this(
                null,
                pipelineStatus,
                workspaceId,
                pmResponse,
                architectResponse,
                developerResponse,
                null,
                null,
                fixAttempts,
                stopReason,
                null,
                List.of(),
                executionTrace
        );
    }

    public PipelineResponse(
            PipelineStatus pipelineStatus,
            String workspaceId,
            PmResponse pmResponse,
            ArchitectResponse architectResponse,
            DeveloperResponse developerResponse,
            TesterResponse testerResponse,
            PrResult prResult,
            int fixAttempts,
            String stopReason,
            List<String> executionTrace
    ) {
        this(
                null,
                pipelineStatus,
                workspaceId,
                pmResponse,
                architectResponse,
                developerResponse,
                testerResponse,
                prResult,
                fixAttempts,
                stopReason,
                null,
                List.of(),
                executionTrace
        );
    }
}
