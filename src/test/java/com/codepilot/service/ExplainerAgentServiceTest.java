package com.codepilot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.codepilot.model.ExplainerResponse;
import com.codepilot.tools.WorkspaceRepositoryTools;
import com.codepilot.tools.WorkspaceToolFactory;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;

class ExplainerAgentServiceTest {

    private static final Resource DUMMY_PROMPT = new ByteArrayResource("explainer".getBytes());

    @Test
    @SuppressWarnings("unchecked")
    void usesOnlyReadOnlyToolsAndReturnsExplanation() {
        ChatClient chatClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec spec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec call = mock(ChatClient.CallResponseSpec.class);
        WorkspaceToolFactory toolFactory = mock(WorkspaceToolFactory.class);
        WorkspaceRepositoryTools readOnlyTools = mock(WorkspaceRepositoryTools.class);

        when(toolFactory.forWorkspace("demo-repo")).thenReturn(readOnlyTools);
        when(chatClient.prompt()).thenReturn(spec);
        when(spec.system(any(Resource.class))).thenReturn(spec);
        when(spec.user(any(Consumer.class))).thenReturn(spec);
        when(spec.tools(readOnlyTools)).thenReturn(spec);
        when(spec.call()).thenReturn(call);
        when(call.entity(ExplainerResponse.class)).thenReturn(new ExplainerResponse(
                "AddController Overview",
                "POST /api/add delegates calculation to AddService.",
                List.of("src/main/java/com/codepilot/AddController.java"),
                List.of("Would you like to know how validation errors are formatted?")));

        ExplainerAgentService service = new ExplainerAgentService(chatClient, DUMMY_PROMPT, toolFactory);
        ExplainerResponse result = service.explain("How does AddController work?", "demo-repo");

        assertThat(result.title()).isEqualTo("AddController Overview");
        assertThat(result.answer()).contains("POST /api/add");
        assertThat(result.keyFiles()).containsExactly("src/main/java/com/codepilot/AddController.java");
        verify(toolFactory).forWorkspace("demo-repo");
        verify(toolFactory, never()).developerToolsForWorkspace(any());
        verify(toolFactory, never()).testerToolsForWorkspace(any());
    }

    @Test
    void rejectsBlankQuestion() {
        ExplainerAgentService service = new ExplainerAgentService(
                mock(ChatClient.class), DUMMY_PROMPT, mock(WorkspaceToolFactory.class));
        assertThatThrownBy(() -> service.explain("   ", "demo-repo"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
