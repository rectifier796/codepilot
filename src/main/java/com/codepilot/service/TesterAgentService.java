package com.codepilot.service;

import com.codepilot.exception.InvalidArchitectResponseException;
import com.codepilot.exception.InvalidPmResponseException;
import com.codepilot.exception.InvalidTesterResponseException;
import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.ArchitectStatus;
import com.codepilot.model.DeveloperResponse;
import com.codepilot.model.DeveloperResponse.GeneratedFile;
import com.codepilot.model.PmResponse;
import com.codepilot.model.PmStatus;
import com.codepilot.model.TesterResponse;
import com.codepilot.tools.WorkspaceToolFactory;
import com.codepilot.tools.WorkspaceToolFactory.DeveloperWorkspaceTools;
import com.codepilot.validator.ArchitectResponseValidator;
import com.codepilot.validator.PmResponseValidator;
import com.codepilot.validator.TesterResponseValidator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Tester (QA Automation) AI Agent that independently designs test cases from PM & Architect specs,
 * reviews Developer implementation and test coverage, adds missing tests inside the workspace,
 * executes the full test suite, and returns actionable failure reports.
 */
@Service
public class TesterAgentService {

    private static final int MAX_VALIDATION_RETRIES = 2;

    private final ChatClient chatClient;
    private final PmResponseValidator pmResponseValidator;
    private final ArchitectResponseValidator architectResponseValidator;
    private final TesterResponseValidator testerResponseValidator;
    private final WorkspaceToolFactory workspaceToolFactory;
    private final ObjectMapper objectMapper;

    public TesterAgentService(
            ChatClient.Builder chatClientBuilder,
            PmResponseValidator pmResponseValidator,
            ArchitectResponseValidator architectResponseValidator,
            TesterResponseValidator testerResponseValidator,
            WorkspaceToolFactory workspaceToolFactory,
            ObjectMapper objectMapper,
            @Value("classpath:/prompts/tester-agent.st") Resource testerSystemPrompt
    ) {
        this.chatClient = chatClientBuilder
                .defaultSystem(testerSystemPrompt)
                .build();
        this.pmResponseValidator = pmResponseValidator;
        this.architectResponseValidator = architectResponseValidator;
        this.testerResponseValidator = testerResponseValidator;
        this.workspaceToolFactory = workspaceToolFactory;
        this.objectMapper = objectMapper;
    }

    /**
     * Runs the Tester Agent against the given workspace using PM, Architect, and Developer outputs.
     */
    public TesterResponse verify(
            PmResponse pmResponse,
            ArchitectResponse architectResponse,
            DeveloperResponse developerResponse,
            String workspaceId) {
        validateInputs(pmResponse, architectResponse, developerResponse, workspaceId);

        String trimmedWorkspaceId = workspaceId.trim();
        DeveloperWorkspaceTools tools = workspaceToolFactory.testerToolsForWorkspace(trimmedWorkspaceId);

        String pmJson = objectMapper.writeValueAsString(pmResponse);
        String archJson = objectMapper.writeValueAsString(architectResponse);
        // Deliberately omit Developer's raw test file contents so test design starts independently.
        String devSummaryJson = objectMapper.writeValueAsString(buildDeveloperSummary(developerResponse));

        TesterResponse validated = LlmValidationRetry.execute(
                "Tester Agent",
                MAX_VALIDATION_RETRIES,
                InvalidTesterResponseException.class,
                validationFeedback -> invokeTesterModel(pmJson, archJson, devSummaryJson, trimmedWorkspaceId, validationFeedback, tools),
                testerResponseValidator::validate,
                InvalidTesterResponseException::new);

        return validated.withWorkspaceAndReport(
                tools.workspaceDir().toString(),
                tools.verificationTools().buildReport());
    }

    private TesterResponse invokeTesterModel(
            String pmJson,
            String archJson,
            String devSummaryJson,
            String workspaceId,
            String validationFeedback,
            DeveloperWorkspaceTools tools) {
        return chatClient.prompt()
                .tools(tools.readTools(), tools.writeTools(), tools.verificationTools())
                .user(user -> user.text("""
                        Perform independent QA verification in workspace "{workspaceId}".
                        1. First, independently design `independentTestCases` strictly from <pm_specification>
                           and <architecture_blueprint> WITHOUT relying on existing Developer tests.
                        2. Next, inspect the production code and existing test files in the workspace,
                           record coverage gaps in `missingCoverageIdentified`, and add missing tests using
                           create_file / update_file / apply_patch (do NOT modify production source files).
                        3. Execute the complete test suite with run_tests, inspect get_test_results
                           (and get_build_logs if compilation fails), and return actionable failureReports
                           if anything fails.{validationFix}

                        <pm_specification>
                        {pmSpec}
                        </pm_specification>

                        <architecture_blueprint>
                        {architecture}
                        </architecture_blueprint>

                        <developer_output>
                        {developerSummary}
                        </developer_output>
                        """)
                        .param("workspaceId", workspaceId)
                        .param("validationFix", LlmValidationRetry.formatFeedbackBlock(validationFeedback))
                        .param("pmSpec", pmJson)
                        .param("architecture", archJson)
                        .param("developerSummary", devSummaryJson))
                .call()
                .entity(TesterResponse.class);
    }

    private static Map<String, Object> buildDeveloperSummary(DeveloperResponse developerResponse) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("status", developerResponse.status());
        summary.put("featureName", developerResponse.featureName());
        summary.put("summary", developerResponse.summary());
        summary.put("implementedRequirements",
                developerResponse.implementedRequirements() != null ? developerResponse.implementedRequirements() : List.of());
        summary.put("productionFilePaths",
                developerResponse.files() != null
                        ? developerResponse.files().stream().map(GeneratedFile::path).toList()
                        : List.of());
        summary.put("assumptions",
                developerResponse.assumptions() != null ? developerResponse.assumptions() : List.of());
        return summary;
    }

    private void validateInputs(
            PmResponse pmResponse,
            ArchitectResponse architectResponse,
            DeveloperResponse developerResponse,
            String workspaceId) {
        if (pmResponse == null) {
            throw new IllegalArgumentException("PM specification cannot be null.");
        }
        try {
            pmResponseValidator.validate(pmResponse);
        } catch (InvalidPmResponseException ex) {
            throw new IllegalArgumentException("Invalid PM specification: " + ex.getMessage());
        }
        if (pmResponse.status() != PmStatus.READY) {
            throw new IllegalArgumentException(
                    "Cannot run Tester Agent while PM specification status is " + pmResponse.status() + ".");
        }

        if (architectResponse == null) {
            throw new IllegalArgumentException("Architecture blueprint cannot be null.");
        }
        try {
            architectResponseValidator.validate(architectResponse);
        } catch (InvalidArchitectResponseException ex) {
            throw new IllegalArgumentException("Invalid architecture blueprint: " + ex.getMessage());
        }
        if (architectResponse.status() != ArchitectStatus.READY) {
            throw new IllegalArgumentException(
                    "Cannot run Tester Agent while architecture status is " + architectResponse.status() + ".");
        }

        if (developerResponse == null) {
            throw new IllegalArgumentException("Developer output cannot be null.");
        }
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new IllegalArgumentException("Workspace ID cannot be empty.");
        }
    }
}
