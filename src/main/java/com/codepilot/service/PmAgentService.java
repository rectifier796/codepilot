package com.codepilot.service;

import com.codepilot.exception.InvalidPmResponseException;
import com.codepilot.model.PmResponse;
import com.codepilot.tools.WorkspaceRepositoryTools;
import com.codepilot.tools.WorkspaceToolFactory;
import com.codepilot.validator.PmResponseValidator;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

@Service
public class PmAgentService {

    private static final int MAX_REQUIREMENT_LENGTH = 10_000;
    private static final int MAX_VALIDATION_RETRIES = 2;

    private final ChatClient chatClient;
    private final PmResponseValidator validator;
    private final WorkspaceToolFactory workspaceToolFactory;

    public PmAgentService(
            ChatClient.Builder chatClientBuilder,
            PmResponseValidator validator,
            WorkspaceToolFactory workspaceToolFactory,
            @Value("classpath:/prompts/pm-agent.st") Resource pmSystemPrompt) {
        this.chatClient = chatClientBuilder
                .defaultSystem(pmSystemPrompt)
                .build();
        this.validator = validator;
        this.workspaceToolFactory = workspaceToolFactory;
    }

    public PmResponse refine(String requirement, String workspaceId) {
        return refine(requirement, workspaceId, null);
    }

    public PmResponse refine(String requirement, String workspaceId, String clarificationContext) {
        validateInput(requirement, workspaceId);

        String trimmedWorkspaceId = workspaceId.trim();
        WorkspaceRepositoryTools tools = workspaceToolFactory.forWorkspace(trimmedWorkspaceId);
        String clarificationBlock = (clarificationContext != null && !clarificationContext.isBlank())
                ? "\n\n<clarification_context>\n" + clarificationContext.trim()
                        + "\n</clarification_context>\n"
                        + "Incorporate the clarifications above to produce a complete READY specification. "
                        + "Only ask follow-up questions if an essential product decision is still missing."
                : "";

        return LlmValidationRetry.execute(
                "PM Agent",
                MAX_VALIDATION_RETRIES,
                InvalidPmResponseException.class,
                validationFeedback -> chatClient.prompt()
                        .tools(tools)
                        .user(user -> user.text("""
                                Analyze the following user requirement in the context of workspace "{workspaceId}".
                                Use the available repository inspection tools (get_repository_structure, search_code,
                                read_file, find_symbol, get_file_dependencies, search_references) as needed to confirm
                                existing features, conventions, files, and dependencies before producing the specification.{clarifications}{validationFix}

                                <user_requirement>
                                {requirement}
                                </user_requirement>
                                """)
                                .param("workspaceId", trimmedWorkspaceId)
                                .param("clarifications", clarificationBlock)
                                .param("validationFix", LlmValidationRetry.formatFeedbackBlock(validationFeedback))
                                .param("requirement", requirement.trim()))
                        .call()
                        .entity(PmResponse.class),
                validator::validate,
                InvalidPmResponseException::new);
    }

    private void validateInput(String requirement, String workspaceId) {
        if (requirement == null || requirement.isBlank()) {
            throw new IllegalArgumentException("Requirement cannot be empty.");
        }
        if (requirement.length() > MAX_REQUIREMENT_LENGTH) {
            throw new IllegalArgumentException(
                    "Requirement exceeds maximum allowed length of " + MAX_REQUIREMENT_LENGTH + " characters.");
        }
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new IllegalArgumentException("Workspace ID cannot be empty.");
        }
    }
}
