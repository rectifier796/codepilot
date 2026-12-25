package com.codepilot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.codepilot.exception.InvalidPmResponseException;
import com.codepilot.exception.WorkspaceNotFoundException;
import com.codepilot.model.PmResponse;
import com.codepilot.model.PmResponse.FunctionalRequirement;
import com.codepilot.model.PmStatus;
import com.codepilot.model.RequirementPriority;
import com.codepilot.tools.WorkspaceRepositoryTools;
import com.codepilot.tools.WorkspaceToolFactory;
import com.codepilot.validator.PmResponseValidator;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;

class PmAgentServiceTest {

    private ChatClient chatClient;
    private ChatClient.ChatClientRequestSpec requestSpec;
    private ChatClient.CallResponseSpec callResponseSpec;
    private WorkspaceToolFactory workspaceToolFactory;
    private PmAgentService service;

    @BeforeEach
    void setUp() {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        chatClient = mock(ChatClient.class);
        requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        workspaceToolFactory = mock(WorkspaceToolFactory.class);

        when(builder.defaultSystem(any(Resource.class))).thenReturn(builder);
        when(builder.build()).thenReturn(chatClient);

        service = new PmAgentService(
                builder,
                new PmResponseValidator(),
                workspaceToolFactory,
                new ByteArrayResource("PM system prompt".getBytes()));
    }

    @Test
    void rejectsEmptyOrOversizedInputOrMissingWorkspaceBeforeCallingLlm() {
        assertThatThrownBy(() -> service.refine(null, "demo-repo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");

        assertThatThrownBy(() -> service.refine("   ", "demo-repo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");

        assertThatThrownBy(() -> service.refine("a".repeat(10_001), "demo-repo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maximum allowed length");

        assertThatThrownBy(() -> service.refine("Build a tracker", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Workspace ID");

        assertThatThrownBy(() -> service.refine("Build a tracker", "   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Workspace ID");

        verifyNoInteractions(workspaceToolFactory, chatClient);
    }

    @Test
    @SuppressWarnings("unchecked")
    void refinesWithWorkspaceToolsAndValidatesLlmResponse() {
        WorkspaceRepositoryTools tools = mock(WorkspaceRepositoryTools.class);
        when(workspaceToolFactory.forWorkspace("demo-repo")).thenReturn(tools);

        PmResponse expected = new PmResponse(
                PmStatus.READY,
                "Password Reset",
                "Add password reset flow to existing auth module.",
                List.of("Self-service recovery"),
                List.of(new FunctionalRequirement("FR-1", "Send reset token", RequirementPriority.MUST_HAVE)),
                List.of("Token expires in 15m"),
                List.of("FR-1: Valid email triggers reset token"),
                List.of("Unknown email returns generic success"),
                List.of("Existing email sender used"),
                List.of("SMS reset"),
                List.of()
        );

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.tools(tools)).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(PmResponse.class)).thenReturn(expected);

        PmResponse actual = service.refine("Add password reset", "  demo-repo  ");
        assertThat(actual).isEqualTo(expected);
        verify(workspaceToolFactory).forWorkspace("demo-repo");
        verify(requestSpec).tools(tools);
    }

    @Test
    void failsBeforeCallingLlmWhenWorkspaceDoesNotExist() {
        when(workspaceToolFactory.forWorkspace("missing"))
                .thenThrow(new WorkspaceNotFoundException("Workspace not found: missing"));

        assertThatThrownBy(() -> service.refine("Add feature", "missing"))
                .isInstanceOf(WorkspaceNotFoundException.class);

        verifyNoInteractions(chatClient);
    }

    @Test
    @SuppressWarnings("unchecked")
    void throwsWhenLlmReturnsInvalidPmResponse() {
        WorkspaceRepositoryTools tools = mock(WorkspaceRepositoryTools.class);
        when(workspaceToolFactory.forWorkspace("demo-repo")).thenReturn(tools);

        PmResponse invalid = new PmResponse(
                PmStatus.READY, "Broken", "Missing FRs",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.tools(tools)).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(PmResponse.class)).thenReturn(invalid);

        assertThatThrownBy(() -> service.refine("Build something", "demo-repo"))
                .isInstanceOf(InvalidPmResponseException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void retriesInternallyAndRecoversWhenPmReferencesUnknownRequirementId() {
        WorkspaceRepositoryTools tools = mock(WorkspaceRepositoryTools.class);
        when(workspaceToolFactory.forWorkspace("demo-repo")).thenReturn(tools);

        PmResponse badRef = new PmResponse(
                PmStatus.READY, "Multiply", "Multiply two numbers.",
                List.of("Arithmetic"),
                List.of(new FunctionalRequirement("FR-1", "Multiply numbers", RequirementPriority.MUST_HAVE)),
                List.of("Fast"),
                List.of("FR-7: Returns product"),
                List.of(), List.of(), List.of(), List.of());

        PmResponse corrected = new PmResponse(
                PmStatus.READY, "Multiply", "Multiply two numbers.",
                List.of("Arithmetic"),
                List.of(new FunctionalRequirement("FR-1", "Multiply numbers", RequirementPriority.MUST_HAVE)),
                List.of("Fast"),
                List.of("FR-1: Returns product"),
                List.of(), List.of(), List.of(), List.of());

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.tools(tools)).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(PmResponse.class)).thenReturn(badRef, corrected);

        PmResponse actual = service.refine("Multiply numbers", "demo-repo");
        assertThat(actual).isEqualTo(corrected);
        verify(callResponseSpec, org.mockito.Mockito.times(2)).entity(PmResponse.class);
    }
}
