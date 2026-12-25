package com.codepilot.service;

import com.codepilot.model.ExplainerResponse;
import com.codepilot.tools.WorkspaceRepositoryTools;
import com.codepilot.tools.WorkspaceToolFactory;
import java.util.List;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

/**
 * Read-only Explainer Agent that answers questions about the workspace codebase using
 * strictly {@link WorkspaceRepositoryTools}. Never modifies files, runs builds, or invokes
 * the SDLC delivery pipeline.
 */
@Service
public class ExplainerAgentService {

    private final ChatClient chatClient;
    private final Resource systemPromptResource;
    private final WorkspaceToolFactory workspaceToolFactory;

    @Autowired
    public ExplainerAgentService(
            ChatClient.Builder chatClientBuilder,
            @Value("classpath:prompts/explainer-agent.st") Resource systemPromptResource,
            WorkspaceToolFactory workspaceToolFactory) {
        this(chatClientBuilder.build(), systemPromptResource, workspaceToolFactory);
    }

    ExplainerAgentService(
            ChatClient chatClient,
            Resource systemPromptResource,
            WorkspaceToolFactory workspaceToolFactory) {
        this.chatClient = chatClient;
        this.systemPromptResource = systemPromptResource;
        this.workspaceToolFactory = workspaceToolFactory;
    }

    /**
     * Inspects the specified workspace (read-only) and explains the answer to {@code question}.
     */
    public ExplainerResponse explain(String question, String workspaceId) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("Question cannot be empty.");
        }
        WorkspaceRepositoryTools readOnlyTools = workspaceToolFactory.forWorkspace(workspaceId);

        ExplainerResponse response = chatClient.prompt()
                .system(systemPromptResource)
                .user(u -> u.text("""
                        Workspace: {workspaceId}

                        User Question:
                        {question}
                        """)
                        .param("workspaceId", workspaceId.trim())
                        .param("question", question.trim()))
                .tools(readOnlyTools)
                .call()
                .entity(ExplainerResponse.class);

        if (response == null || response.answer() == null || response.answer().isBlank()) {
            return new ExplainerResponse(
                    "Project Explanation",
                    "I could not generate a grounded explanation for that question. Try referencing a specific file, class, or endpoint.",
                    List.of(),
                    List.of());
        }
        return new ExplainerResponse(
                response.title() != null && !response.title().isBlank() ? response.title().trim() : "Project Explanation",
                response.answer().trim(),
                response.keyFiles() != null ? response.keyFiles() : List.of(),
                response.followUpQuestions() != null ? response.followUpQuestions() : List.of());
    }
}
