package com.codepilot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.codepilot.exception.InvalidDeveloperResponseException;
import com.codepilot.exception.WorkspaceNotFoundException;
import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.ArchitectResponse.ComponentDesign;
import com.codepilot.model.ArchitectStatus;
import com.codepilot.model.DeveloperResponse;
import com.codepilot.model.DeveloperResponse.GeneratedFile;
import com.codepilot.model.DeveloperResponse.VerificationReport;
import com.codepilot.model.DeveloperStatus;
import com.codepilot.tools.WorkspaceRepositoryTools;
import com.codepilot.tools.WorkspaceToolFactory;
import com.codepilot.tools.WorkspaceToolFactory.DeveloperWorkspaceTools;
import com.codepilot.tools.WorkspaceVerificationTools;
import com.codepilot.tools.WorkspaceWriteTools;
import com.codepilot.validator.ArchitectResponseValidator;
import com.codepilot.validator.DeveloperResponseValidator;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import tools.jackson.core.exc.StreamReadException;
import tools.jackson.databind.ObjectMapper;

class DeveloperAgentServiceTest {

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
    private DeveloperAgentService service;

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
                true, true, 0, List.of(),
                true, true, 4, 4, 0, 0, 0, List.of(),
                false, false, List.of(),
                List.of("run_build", "run_tests"));

        when(builder.defaultSystem(any(Resource.class))).thenReturn(builder);
        when(builder.build()).thenReturn(chatClient);
        when(verificationTools.buildReport()).thenReturn(sampleReport);
        when(workspaceToolFactory.developerToolsForWorkspace("demo-repo"))
                .thenReturn(new DeveloperWorkspaceTools(tempWorkspaceDir, readTools, writeTools, verificationTools));

        service = new DeveloperAgentService(
                builder,
                new ArchitectResponseValidator(),
                new DeveloperResponseValidator(),
                workspaceToolFactory,
                new ObjectMapper(),
                new ByteArrayResource("Developer system prompt".getBytes()));
    }

    @Test
    void rejectsNullUnreadyArchitectureOrMissingWorkspaceBeforeCallingLlm() {
        assertThatThrownBy(() -> service.implement(null, "demo-repo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("null");

        ArchitectResponse unready = new ArchitectResponse(
                ArchitectStatus.NEEDS_CLARIFICATION,
                "App",
                "Unclear blueprint",
                List.of("Java 21"),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

        assertThatThrownBy(() -> service.implement(unready, "demo-repo"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("NEEDS_CLARIFICATION");

        assertThatThrownBy(() -> service.implement(readyArchitecture(), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Workspace ID");

        assertThatThrownBy(() -> service.implement(readyArchitecture(), "   "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Workspace ID");

        verifyNoInteractions(workspaceToolFactory, chatClient);
    }

    @Test
    void failsBeforeCallingLlmWhenWorkspaceDoesNotExist() {
        when(workspaceToolFactory.developerToolsForWorkspace("missing"))
                .thenThrow(new WorkspaceNotFoundException("Workspace not found: missing"));

        assertThatThrownBy(() -> service.implement(readyArchitecture(), "missing"))
                .isInstanceOf(WorkspaceNotFoundException.class);

        verifyNoInteractions(chatClient);
    }

    @Test
    @SuppressWarnings("unchecked")
    void implementsWithAllThreeToolSetsAndAttachesHostVerificationReport() {
        DeveloperResponse llmOutput = new DeveloperResponse(
                DeveloperStatus.COMPLETED,
                "Java Array Sum Method",
                "Generated ArrayMath and unit tests.",
                null,
                List.of(new GeneratedFile("src/main/java/ArrayMath.java", "java", "class ArrayMath {}", "Main")),
                List.of(new GeneratedFile("src/test/java/ArrayMathTest.java", "java", "class ArrayMathTest {}", "Tests")),
                List.of("mvn test"),
                List.of("FR-1: ArrayMath.sum"),
                List.of(),
                List.of()
        );

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.tools(readTools, writeTools, verificationTools)).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(DeveloperResponse.class)).thenReturn(llmOutput);

        DeveloperResponse actual = service.implement(readyArchitecture(), "  demo-repo  ");

        verify(workspaceToolFactory).developerToolsForWorkspace("demo-repo");
        verify(requestSpec).tools(readTools, writeTools, verificationTools);
        assertThat(actual.outputDirectory()).isEqualTo(tempWorkspaceDir.toString());
        assertThat(actual.verificationReport()).isEqualTo(sampleReport);
        assertThat(tempWorkspaceDir.resolve("java-array-sum-method")).doesNotExist();
    }

    @Test
    @SuppressWarnings("unchecked")
    void throwsWhenLlmReturnsInvalidDeveloperResponse() {
        DeveloperResponse invalid = new DeveloperResponse(
                DeveloperStatus.COMPLETED, "Broken", "No files", null,
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of());

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.tools(readTools, writeTools, verificationTools)).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(DeveloperResponse.class)).thenReturn(invalid);

        assertThatThrownBy(() -> service.implement(readyArchitecture(), "demo-repo"))
                .isInstanceOf(InvalidDeveloperResponseException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void deduplicatesTestFileRepeatedInSourceFiles() {
        GeneratedFile mainFile = new GeneratedFile("src/main/java/customerlogin/LoginService.java", "java", "class LoginService {}", "Service");
        GeneratedFile testFile = new GeneratedFile("src/test/java/customerlogin/LoginSecurityTest.java", "java", "class LoginSecurityTest {}", "Tests");

        DeveloperResponse overlapped = new DeveloperResponse(
                DeveloperStatus.COMPLETED,
                "Customer Login",
                "Implemented login.",
                null,
                List.of(mainFile, testFile),
                List.of(testFile),
                List.of("mvn test"),
                List.of("FR-1: LoginService"),
                List.of(),
                List.of()
        );

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.tools(readTools, writeTools, verificationTools)).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(DeveloperResponse.class)).thenReturn(overlapped);

        DeveloperResponse actual = service.implement(readyArchitecture(), "demo-repo");
        assertThat(actual.files()).containsExactly(mainFile);
        assertThat(actual.testFiles()).containsExactly(testFile);
        assertThat(actual.outputDirectory()).isEqualTo(tempWorkspaceDir.toString());
        assertThat(actual.verificationReport()).isEqualTo(sampleReport);
    }

    @Test
    @SuppressWarnings("unchecked")
    void movesMisplacedTestFileIntoTestFilesWhenTestFilesEmpty() {
        GeneratedFile mainFile = new GeneratedFile("src/main/java/ArrayMath.java", "java", "class ArrayMath {}", "Main");
        GeneratedFile misplacedTest = new GeneratedFile("src/test/java/ArrayMathTest.java", "java", "class ArrayMathTest {}", "Tests");

        DeveloperResponse misplaced = new DeveloperResponse(
                DeveloperStatus.COMPLETED,
                "Java Array Sum Method",
                "Implemented ArrayMath.",
                null,
                List.of(mainFile, misplacedTest),
                List.of(),
                List.of("mvn test"),
                List.of("FR-1: ArrayMath"),
                List.of(),
                List.of()
        );

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.tools(readTools, writeTools, verificationTools)).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(DeveloperResponse.class)).thenReturn(misplaced);

        DeveloperResponse actual = service.implement(readyArchitecture(), "demo-repo");
        assertThat(actual.files()).containsExactly(mainFile);
        assertThat(actual.testFiles()).containsExactly(misplacedTest);
    }

    @Test
    @SuppressWarnings("unchecked")
    void retriesOnceWhenLlmReturnsMalformedJson() {
        DeveloperResponse valid = new DeveloperResponse(
                DeveloperStatus.COMPLETED,
                "Java Array Sum Method",
                "Recovered on retry.",
                null,
                List.of(new GeneratedFile("src/main/java/ArrayMath.java", "java", "class ArrayMath {}", "Main")),
                List.of(new GeneratedFile("src/test/java/ArrayMathTest.java", "java", "class ArrayMathTest {}", "Tests")),
                List.of("mvn test"),
                List.of("FR-1: ArrayMath"),
                List.of(),
                List.of()
        );

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.tools(readTools, writeTools, verificationTools)).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(DeveloperResponse.class))
                .thenThrow(new StreamReadException(null, "Unexpected close marker ']'"))
                .thenReturn(valid);

        DeveloperResponse actual = service.implement(readyArchitecture(), "demo-repo");
        assertThat(actual.summary()).isEqualTo("Recovered on retry.");
        assertThat(actual.verificationReport()).isEqualTo(sampleReport);
    }

    private static ArchitectResponse readyArchitecture() {
        return new ArchitectResponse(
                ArchitectStatus.READY,
                "Java Array Sum Method",
                "Stateless utility class.",
                List.of("Java 21"),
                List.of(new ComponentDesign("ArrayMath", "UTILITY", "Computes sum of array", List.of())),
                List.of(),
                List.of(),
                List.of(),
                List.of("Create ArrayMath.sum"),
                List.of("Test positive, negative, and empty arrays"),
                List.of()
        );
    }
}
