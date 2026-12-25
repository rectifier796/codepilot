package com.codepilot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.codepilot.exception.InvalidArchitectResponseException;
import com.codepilot.exception.WorkspaceNotFoundException;
import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.ArchitectResponse.ComponentDesign;
import com.codepilot.model.ArchitectStatus;
import com.codepilot.model.PmResponse;
import com.codepilot.model.PmResponse.FunctionalRequirement;
import com.codepilot.model.PmStatus;
import com.codepilot.model.RequirementPriority;
import com.codepilot.tools.WorkspaceRepositoryTools;
import com.codepilot.tools.WorkspaceToolFactory;
import com.codepilot.validator.ArchitectResponseValidator;
import com.codepilot.validator.PmResponseValidator;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import tools.jackson.databind.ObjectMapper;

class TechArchitectServiceTest {

    private ChatClient chatClient;
    private ChatClient.ChatClientRequestSpec requestSpec;
    private ChatClient.CallResponseSpec callResponseSpec;
    private WorkspaceToolFactory workspaceToolFactory;
    private TechArchitectService service;

    @BeforeEach
    void setUp() {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        chatClient = mock(ChatClient.class);
        requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        workspaceToolFactory = mock(WorkspaceToolFactory.class);

        when(builder.defaultSystem(any(Resource.class))).thenReturn(builder);
        when(builder.build()).thenReturn(chatClient);

        service = new TechArchitectService(
                builder,
                new PmResponseValidator(),
                new ArchitectResponseValidator(),
                workspaceToolFactory,
                new ObjectMapper(),
                new ByteArrayResource("Architect system prompt".getBytes()));
    }

    @Test
    void rejectsNullNeedsClarificationOrMissingWorkspaceBeforeCallingLlm() {
        assertThatThrownBy(() -> service.design(null, "demo-repo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("null");

        PmResponse needsClarification = new PmResponse(
                PmStatus.NEEDS_CLARIFICATION,
                "App",
                "Unclear app",
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of("What should the app do?")
        );

        assertThatThrownBy(() -> service.design(needsClarification, "demo-repo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("NEEDS_CLARIFICATION");

        assertThatThrownBy(() -> service.design(readyPmResponse(), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Workspace ID");

        assertThatThrownBy(() -> service.design(readyPmResponse(), "   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Workspace ID");

        verifyNoInteractions(workspaceToolFactory, chatClient);
    }

    @Test
    @SuppressWarnings("unchecked")
    void designsWithWorkspaceToolsAndValidatesArchitecture() {
        WorkspaceRepositoryTools tools = mock(WorkspaceRepositoryTools.class);
        when(workspaceToolFactory.forWorkspace("demo-repo")).thenReturn(tools);

        ArchitectResponse expected = new ArchitectResponse(
                ArchitectStatus.READY,
                "Password Reset",
                "Extends existing AuthService with token issuance.",
                List.of("Java 21", "Spring Boot"),
                List.of(new ComponentDesign("PasswordResetService", "SERVICE", "Issues and verifies reset tokens", List.of("AuthService"))),
                List.of(),
                List.of(),
                List.of(),
                List.of("Add PasswordResetService reusing TokenStore"),
                List.of("Verify expired token rejection"),
                List.of()
        );

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.tools(tools)).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(ArchitectResponse.class)).thenReturn(expected);

        ArchitectResponse actual = service.design(readyPmResponse(), "  demo-repo  ");
        assertThat(actual).isEqualTo(expected);
        verify(workspaceToolFactory).forWorkspace("demo-repo");
        verify(requestSpec).tools(tools);
    }

    @Test
    void failsBeforeCallingLlmWhenWorkspaceDoesNotExist() {
        when(workspaceToolFactory.forWorkspace("missing"))
                .thenThrow(new WorkspaceNotFoundException("Workspace not found: missing"));

        assertThatThrownBy(() -> service.design(readyPmResponse(), "missing"))
                .isInstanceOf(WorkspaceNotFoundException.class);

        verifyNoInteractions(chatClient);
    }

    @Test
    @SuppressWarnings("unchecked")
    void throwsWhenLlmReturnsInvalidArchitecture() {
        WorkspaceRepositoryTools tools = mock(WorkspaceRepositoryTools.class);
        when(workspaceToolFactory.forWorkspace("demo-repo")).thenReturn(tools);

        ArchitectResponse invalid = new ArchitectResponse(
                ArchitectStatus.READY, "Broken", "No components",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.tools(tools)).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(ArchitectResponse.class)).thenReturn(invalid);

        assertThatThrownBy(() -> service.design(readyPmResponse(), "demo-repo"))
                .isInstanceOf(InvalidArchitectResponseException.class);
    }

    private static PmResponse readyPmResponse() {
        return new PmResponse(
                PmStatus.READY,
                "Java Array Sum Method",
                "Calculate sum of elements in a numeric array.",
                List.of("Reusable sum calculation"),
                List.of(new FunctionalRequirement("FR-1", "Return sum of array elements", RequirementPriority.MUST_HAVE)),
                List.of("O(n) time complexity"),
                List.of("FR-1: Given [1,2,3], returns 6"),
                List.of("Empty array"),
                List.of("Standard numeric behavior"),
                List.of("Sorting"),
                List.of()
        );
    }
}
