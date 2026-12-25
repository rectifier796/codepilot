package com.codepilot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.codepilot.exception.WorkspaceNotFoundException;
import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.ArchitectResponse.ComponentDesign;
import com.codepilot.model.ArchitectStatus;
import com.codepilot.model.DeveloperResponse;
import com.codepilot.model.DeveloperResponse.GeneratedFile;
import com.codepilot.model.DeveloperResponse.VerificationReport;
import com.codepilot.model.DeveloperStatus;
import com.codepilot.model.PmResponse;
import com.codepilot.model.PmResponse.FunctionalRequirement;
import com.codepilot.model.PmStatus;
import com.codepilot.model.RequirementPriority;
import com.codepilot.model.TesterResponse;
import com.codepilot.model.TesterResponse.TestCaseSpec;
import com.codepilot.model.TesterStatus;
import com.codepilot.tools.WorkspaceRepositoryTools;
import com.codepilot.tools.WorkspaceToolFactory;
import com.codepilot.tools.WorkspaceToolFactory.DeveloperWorkspaceTools;
import com.codepilot.tools.WorkspaceVerificationTools;
import com.codepilot.tools.WorkspaceWriteTools;
import com.codepilot.validator.ArchitectResponseValidator;
import com.codepilot.validator.PmResponseValidator;
import com.codepilot.validator.TesterResponseValidator;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.ByteArrayResource;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.ObjectMapper;

class TesterAgentServiceTest {

    @TempDir
    Path tempWorkspaceDir;

    private ChatClient chatClient;
    private ChatClient.ChatClientRequestSpec requestSpec;
    private ChatClient.CallResponseSpec callResponseSpec;
    private WorkspaceToolFactory workspaceToolFactory;
    private WorkspaceRepositoryTools readTools;
    private WorkspaceWriteTools writeTools;
    private WorkspaceVerificationTools verificationTools;
    private VerificationReport sampleReport;
    private TesterAgentService service;

    @BeforeEach
    void setUp() {
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        chatClient = mock(ChatClient.class);
        requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        workspaceToolFactory = mock(WorkspaceToolFactory.class);
        readTools = mock(WorkspaceRepositoryTools.class);
        writeTools = mock(WorkspaceWriteTools.class);
        verificationTools = mock(WorkspaceVerificationTools.class);
        sampleReport = new VerificationReport(
                false, false, 0, List.of(),
                true, true, 6, 6, 0, 0, 0, List.of(),
                false, false, List.of(), List.of("run_tests", "get_test_results"));

        when(builder.defaultSystem(any(org.springframework.core.io.Resource.class))).thenReturn(builder);
        when(builder.build()).thenReturn(chatClient);
        when(verificationTools.buildReport()).thenReturn(sampleReport);
        when(workspaceToolFactory.testerToolsForWorkspace("demo-repo"))
                .thenReturn(new DeveloperWorkspaceTools(tempWorkspaceDir, readTools, writeTools, verificationTools));

        service = new TesterAgentService(
                builder,
                new PmResponseValidator(),
                new ArchitectResponseValidator(),
                new TesterResponseValidator(),
                workspaceToolFactory,
                new ObjectMapper(),
                new ByteArrayResource("Tester prompt".getBytes()));
    }

    @Test
    void rejectsInvalidInputsBeforeCallingLlm() {
        assertThatThrownBy(() -> service.verify(null, readyArchitect(), readyDeveloper(), "demo-repo"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.verify(readyPm(), null, readyDeveloper(), "demo-repo"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.verify(readyPm(), readyArchitect(), null, "demo-repo"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.verify(readyPm(), readyArchitect(), readyDeveloper(), "  "))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(workspaceToolFactory, chatClient);
    }

    @Test
    void failsBeforeCallingLlmWhenWorkspaceDoesNotExist() {
        when(workspaceToolFactory.testerToolsForWorkspace("missing"))
                .thenThrow(new WorkspaceNotFoundException("Workspace not found: missing"));

        assertThatThrownBy(() -> service.verify(readyPm(), readyArchitect(), readyDeveloper(), "missing"))
                .isInstanceOf(WorkspaceNotFoundException.class);

        verifyNoInteractions(chatClient);
    }

    @Test
    @SuppressWarnings("unchecked")
    void verifiesWithToolsOmitsRawDevTestsFromPromptAndAttachesHostReport() {
        TesterResponse llmOutput = new TesterResponse(
                TesterStatus.PASSED, "Multiply", "Coverage complete and all tests pass.", null,
                List.of(new TestCaseSpec("TC-1", "FR-1", "Multiply two decimals", "UNIT", "Exact product")),
                List.of("src/test/java/CalcTest.java"), List.of(), List.of(), List.of(), List.of(), null);

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.tools(readTools, writeTools, verificationTools)).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(TesterResponse.class)).thenReturn(llmOutput);

        TesterResponse actual = service.verify(readyPm(), readyArchitect(), readyDeveloper(), " demo-repo ");

        verify(workspaceToolFactory).testerToolsForWorkspace("demo-repo");
        verify(requestSpec).tools(readTools, writeTools, verificationTools);
        assertThat(actual.workspaceDirectory()).isEqualTo(tempWorkspaceDir.toString());
        assertThat(actual.testExecutionReport()).isEqualTo(sampleReport);

        ArgumentCaptor<Consumer<ChatClient.PromptUserSpec>> userCaptor = ArgumentCaptor.forClass(Consumer.class);
        verify(requestSpec).user(userCaptor.capture());
        ChatClient.PromptUserSpec userSpec = mock(ChatClient.PromptUserSpec.class);
        when(userSpec.text(any(String.class))).thenReturn(userSpec);
        when(userSpec.param(any(String.class), any())).thenReturn(userSpec);
        userCaptor.getValue().accept(userSpec);

        ArgumentCaptor<Object> devParamCaptor = ArgumentCaptor.forClass(Object.class);
        verify(userSpec).param(org.mockito.ArgumentMatchers.eq("developerSummary"), devParamCaptor.capture());
        assertThat(devParamCaptor.getValue().toString()).doesNotContain("DEV_TEST_SECRET_MARKER");
    }

    @Test
    @SuppressWarnings("unchecked")
    void retriesOnceOnMalformedJson() {
        TesterResponse valid = new TesterResponse(
                TesterStatus.PASSED, "Multiply", "Recovered on retry.", null,
                List.of(new TestCaseSpec("TC-1", "FR-1", "Scenario", "UNIT", "Expected")),
                List.of(), List.of(), List.of(), List.of(), List.of(), null);

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.tools(readTools, writeTools, verificationTools)).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(TesterResponse.class))
                .thenThrow(new StreamReadException(null, "Malformed JSON"))
                .thenReturn(valid);

        TesterResponse actual = service.verify(readyPm(), readyArchitect(), readyDeveloper(), "demo-repo");
        assertThat(actual.summary()).isEqualTo("Recovered on retry.");
        assertThat(actual.testExecutionReport()).isEqualTo(sampleReport);
    }

    private static PmResponse readyPm() {
        return new PmResponse(
                PmStatus.READY, "Multiply", "Multiply two numbers",
                List.of("Arithmetic"),
                List.of(new FunctionalRequirement("FR-1", "Multiply numbers", RequirementPriority.MUST_HAVE)),
                List.of("Fast"), List.of("FR-1: 2 * 3 returns 6"),
                List.of(), List.of(), List.of(), List.of());
    }

    private static ArchitectResponse readyArchitect() {
        return new ArchitectResponse(
                ArchitectStatus.READY, "Multiply", "Adds multiply operation",
                List.of("Java 21"),
                List.of(new ComponentDesign("CalcService", "SERVICE", "Multiplies values", List.of())),
                List.of(), List.of(), List.of(),
                List.of("Add multiply"), List.of("Test multiply"), List.of());
    }

    private static DeveloperResponse readyDeveloper() {
        return new DeveloperResponse(
                DeveloperStatus.COMPLETED, "Multiply", "Implemented multiply",
                "C:/workspace/demo-repo",
                List.of(new GeneratedFile("src/main/java/CalcService.java", "java", "class CalcService {}", "Service")),
                List.of(new GeneratedFile("src/test/java/CalcTest.java", "java", "class CalcTest { /* DEV_TEST_SECRET_MARKER */ }", "Test")),
                List.of("mvn test"), List.of("FR-1"), List.of(), List.of(), null);
    }
}
