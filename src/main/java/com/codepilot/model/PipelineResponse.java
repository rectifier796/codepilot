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
        List<String> executionTrace,
        ExplainerResponse explainerResponse
) {
    public PipelineResponse(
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
        this(
                runId,
                pipelineStatus,
                workspaceId,
                pmResponse,
                architectResponse,
                developerResponse,
                testerResponse,
                prResult,
                fixAttempts,
                stopReason,
                clarificationSource,
                clarificationQuestions,
                executionTrace,
                null
        );
    }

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
                executionTrace,
                null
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
                executionTrace,
                null
        );
    }
}
