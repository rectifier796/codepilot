package com.codepilot.service;

import com.codepilot.exception.InvalidArchitectResponseException;
import com.codepilot.exception.InvalidPmResponseException;
import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.PmResponse;
import com.codepilot.model.PmStatus;
import com.codepilot.tools.WorkspaceRepositoryTools;
import com.codepilot.tools.WorkspaceToolFactory;
import com.codepilot.validator.ArchitectResponseValidator;
import com.codepilot.validator.PmResponseValidator;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Tech Architect AI Agent that converts a validated {@link PmResponse} into an {@link ArchitectResponse}.
 */
@Service
public class TechArchitectService {

    private static final int MAX_VALIDATION_RETRIES = 2;

    private final ChatClient chatClient;
    private final PmResponseValidator pmResponseValidator;
    private final ArchitectResponseValidator architectResponseValidator;
    private final WorkspaceToolFactory workspaceToolFactory;
    private final ObjectMapper objectMapper;

    public TechArchitectService(
            ChatClient.Builder chatClientBuilder,
            PmResponseValidator pmResponseValidator,
            ArchitectResponseValidator architectResponseValidator,
            WorkspaceToolFactory workspaceToolFactory,
            ObjectMapper objectMapper,
            @Value("classpath:/prompts/architect-agent.st") Resource architectSystemPrompt
    ) {
        this.chatClient = chatClientBuilder
                .defaultSystem(architectSystemPrompt)
                .build();
        this.pmResponseValidator = pmResponseValidator;
        this.architectResponseValidator = architectResponseValidator;
        this.workspaceToolFactory = workspaceToolFactory;
        this.objectMapper = objectMapper;
    }

    /**
     * Designs a technical architecture from a ready PM specification in the context of the required workspace.
     *
     * @param pmResponse  validated output from the Product Manager Agent
     * @param workspaceId required workspace ID to inspect for existing codebase context
     * @return validated technical architecture for the Developer Agent
     */
    public ArchitectResponse design(PmResponse pmResponse, String workspaceId) {
        return design(pmResponse, workspaceId, null);
    }

    /**
     * Designs a technical architecture from a ready PM specification in the context of the required workspace,
     * optionally incorporating follow-up answers supplied by the user.
     *
     * @param pmResponse           validated output from the Product Manager Agent
     * @param workspaceId          required workspace ID to inspect for existing codebase context
     * @param clarificationContext optional follow-up answers resolving previous architect questions
     * @return validated technical architecture for the Developer Agent
     */
    public ArchitectResponse design(PmResponse pmResponse, String workspaceId, String clarificationContext) {
        validateInput(pmResponse, workspaceId);

        String trimmedWorkspaceId = workspaceId.trim();
        WorkspaceRepositoryTools tools = workspaceToolFactory.forWorkspace(trimmedWorkspaceId);
        String specJson = objectMapper.writeValueAsString(pmResponse);
        String clarificationBlock = (clarificationContext != null && !clarificationContext.isBlank())
                ? "\n\n<user_clarifications>\n" + clarificationContext.trim()
                        + "\n</user_clarifications>\n"
                        + "Incorporate the user clarifications above and produce a READY architecture unless a critical conflict remains."
                : "";

        return LlmValidationRetry.execute(
                "Tech Architect Agent",
                MAX_VALIDATION_RETRIES,
                InvalidArchitectResponseException.class,
                validationFeedback -> chatClient.prompt()
                        .tools(tools)
                        .user(user -> user.text("""
                                Design the technical architecture for the following Product Manager specification
                                in the context of workspace "{workspaceId}".
                                Use the available repository inspection tools (get_repository_structure, search_code,
                                read_file, find_symbol, get_file_dependencies, search_references) as needed to align
                                with existing modules, conventions, APIs, data models, and dependencies.{clarifications}{validationFix}

                                <pm_specification>
                                {specification}
                                </pm_specification>
                                """)
                                .param("workspaceId", trimmedWorkspaceId)
                                .param("clarifications", clarificationBlock)
                                .param("validationFix", LlmValidationRetry.formatFeedbackBlock(validationFeedback))
                                .param("specification", specJson))
                        .call()
                        .entity(ArchitectResponse.class),
                architectResponseValidator::validate,
                InvalidArchitectResponseException::new);
    }

    private void validateInput(PmResponse pmResponse, String workspaceId) {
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
                    "Cannot design architecture while PM specification status is " + pmResponse.status() + ".");
        }
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new IllegalArgumentException("Workspace ID cannot be empty.");
        }
    }
}
