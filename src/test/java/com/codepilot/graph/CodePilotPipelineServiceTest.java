package com.codepilot.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.codepilot.exception.WorkspaceNotFoundException;
import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.ArchitectResponse.ComponentDesign;
import com.codepilot.model.ArchitectStatus;
import com.codepilot.model.ClarificationTarget;
import com.codepilot.model.DeveloperResponse;
import com.codepilot.model.DeveloperResponse.GeneratedFile;
import com.codepilot.model.DeveloperResponse.VerificationReport;
import com.codepilot.model.DeveloperStatus;
import com.codepilot.model.ExplainerResponse;
import com.codepilot.model.PipelineResponse;
import com.codepilot.model.PipelineStatus;
import com.codepilot.model.PmResponse;
import com.codepilot.model.PmResponse.FunctionalRequirement;
import com.codepilot.model.PmStatus;
import com.codepilot.model.PrResult;
import com.codepilot.model.RequirementGateResult;
import com.codepilot.model.RequirementGateResult.Category;
import com.codepilot.model.RequirementGateResult.Verdict;
import com.codepilot.model.RequirementPriority;
import com.codepilot.model.TesterResponse;
import com.codepilot.model.TesterResponse.FailureReport;
import com.codepilot.model.TesterResponse.TestCaseSpec;
import com.codepilot.model.TesterStatus;
import com.codepilot.service.DeveloperAgentService;
import com.codepilot.service.ExplainerAgentService;
import com.codepilot.service.PmAgentService;
import com.codepilot.service.PrManagementService;
import com.codepilot.service.RequirementGateService;
import com.codepilot.service.TechArchitectService;
import com.codepilot.service.TesterAgentService;
import com.codepilot.service.WorkspaceService;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class CodePilotPipelineServiceTest {

    private WorkspaceService workspaceService;
    private RequirementGateService requirementGateService;
    private ExplainerAgentService explainerAgentService;
    private PmAgentService pmAgentService;
    private TechArchitectService techArchitectService;
    private DeveloperAgentService developerAgentService;
    private TesterAgentService testerAgentService;
    private PrManagementService prManagementService;
    private CodePilotPipelineService pipelineService;

    @BeforeEach
    void setUp() {
        workspaceService = mock(WorkspaceService.class);
        requirementGateService = mock(RequirementGateService.class);
        explainerAgentService = mock(ExplainerAgentService.class);
        pmAgentService = mock(PmAgentService.class);
        techArchitectService = mock(TechArchitectService.class);
        developerAgentService = mock(DeveloperAgentService.class);
        testerAgentService = mock(TesterAgentService.class);
        prManagementService = mock(PrManagementService.class);

        when(workspaceService.resolveWorkspace("demo-repo")).thenReturn(Path.of("C:/workspace/demo-repo"));
        when(requirementGateService.evaluate(any(), any()))
                .thenReturn(RequirementGateResult.allow(Category.FEATURE, "Valid requirement."));
        when(prManagementService.createPullRequest(eq("demo-repo"), any(), any(), any(), any()))
                .thenReturn(new PrResult(true, "CREATED", "codepilot/multiply-abc123", "main", "sha1",
                        7, "https://github.com/acme/demo/pull/7", "Add multiply", "Body", "PR #7 created."));

        pipelineService = new CodePilotPipelineService(
                workspaceService,
                requirementGateService,
                explainerAgentService,
                pmAgentService,
                techArchitectService,
                developerAgentService,
                testerAgentService,
                prManagementService,
                new ObjectMapper());
    }

    @Test
    void runsFullHappyPathAcrossAllSixNodes() {
        PmResponse pm = readyPm();
        ArchitectResponse arch = readyArchitect();
        DeveloperResponse dev = completedDev(passingReport());
        TesterResponse tester = passedTester();

        when(pmAgentService.refine("Add multiply endpoint", "demo-repo", null)).thenReturn(pm);
        when(techArchitectService.design(eq(pm), eq("demo-repo"), isNull())).thenReturn(arch);
        when(developerAgentService.implement(eq(arch), eq("demo-repo"), isNull())).thenReturn(dev);
        when(testerAgentService.verify(eq(pm), eq(arch), eq(dev), eq("demo-repo"))).thenReturn(tester);

        PipelineResponse result = pipelineService.run("demo-repo", "Add multiply endpoint", 1);

        assertThat(result.pipelineStatus()).isEqualTo(PipelineStatus.COMPLETED);
        assertThat(result.runId()).isNotBlank();
        assertThat(result.workspaceId()).isEqualTo("demo-repo");
        assertThat(result.prResult().created()).isTrue();
        assertThat(result.executionTrace()).containsExactly(
                "validate_workspace", "validate_requirement", "pm_agent", "architect_agent", "developer_agent", "tester_agent", "create_pr");
    }

    @Test
    void streamsLiveNodeAndToolEventsIncludingTesterAgent() {
        PmResponse pm = readyPm();
        ArchitectResponse arch = readyArchitect();
        DeveloperResponse dev = completedDev(passingReport());
        TesterResponse tester = passedTester();

        when(pmAgentService.refine("Add multiply endpoint", "demo-repo", null)).thenAnswer(inv -> {
            PipelineEventBus.emitTool("get_repository_structure", ".");
            return pm;
        });
        when(techArchitectService.design(eq(pm), eq("demo-repo"), isNull())).thenReturn(arch);
        when(developerAgentService.implement(eq(arch), eq("demo-repo"), isNull())).thenAnswer(inv -> {
            PipelineEventBus.emitTool("create_file", "src/main/java/CalcService.java");
            PipelineEventBus.emitFileChanged("src/main/java/CalcService.java", "CREATED");
            return dev;
        });
        when(testerAgentService.verify(eq(pm), eq(arch), eq(dev), eq("demo-repo"))).thenAnswer(inv -> {
            PipelineEventBus.emitTool("run_tests", "MAVEN executing...");
            return tester;
        });

        List<PipelineEvent> events = new CopyOnWriteArrayList<>();
        PipelineResponse result = pipelineService.run("demo-repo", "Add multiply endpoint", 1, events::add);

        assertThat(result.pipelineStatus()).isEqualTo(PipelineStatus.COMPLETED);
        assertThat(events).extracting(PipelineEvent::type).contains(
                "node_started", "node_completed", "tool_call", "file_changed");
        assertThat(events)
                .filteredOn(e -> "tool_call".equals(e.type()))
                .extracting(e -> e.data().get("tool"))
                .containsExactly("get_repository_structure", "create_file", "run_tests");
    }

    @Test
    void pausesForPmClarificationAndResumesToCompletionWithUserAnswerOnly() {
        PmResponse unclearPm = new PmResponse(
                PmStatus.NEEDS_CLARIFICATION, "App", "Vague requirement",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of("Should the app support login?"));
        PmResponse clarifiedPm = readyPm();
        ArchitectResponse arch = readyArchitect();
        DeveloperResponse dev = completedDev(passingReport());
        TesterResponse tester = passedTester();

        when(pmAgentService.refine("Build an app", "demo-repo", null)).thenReturn(unclearPm);
        when(pmAgentService.refine(eq("Build an app"), eq("demo-repo"), contains("No login needed")))
                .thenReturn(clarifiedPm);
        when(techArchitectService.design(eq(clarifiedPm), eq("demo-repo"), isNull())).thenReturn(arch);
        when(developerAgentService.implement(eq(arch), eq("demo-repo"), isNull())).thenReturn(dev);
        when(testerAgentService.verify(eq(clarifiedPm), eq(arch), eq(dev), eq("demo-repo"))).thenReturn(tester);

        PipelineResponse paused = pipelineService.run("demo-repo", "Build an app", 1);

        assertThat(paused.pipelineStatus()).isEqualTo(PipelineStatus.NEEDS_CLARIFICATION);
        assertThat(paused.clarificationSource()).isEqualTo("PM");
        assertThat(paused.clarificationQuestions()).containsExactly("Should the app support login?");
        assertThat(paused.executionTrace()).containsExactly("validate_workspace", "validate_requirement", "pm_agent");
        verifyNoInteractions(techArchitectService, developerAgentService, testerAgentService, prManagementService);

        PipelineResponse resumed = pipelineService.resume(paused.runId(), "No login needed");

        assertThat(resumed.pipelineStatus()).isEqualTo(PipelineStatus.COMPLETED);
        assertThat(resumed.executionTrace()).containsExactly(
                "pm_agent", "architect_agent", "developer_agent", "tester_agent", "create_pr");
        verify(pmAgentService).refine(eq("Build an app"), eq("demo-repo"), contains("No login needed"));
    }

    @Test
    void loopsArchitectClarificationBackToPmAutomaticallyWhenTargetIsPm() {
        PmResponse pmInitial = readyPm();
        PmResponse pmRefined = new PmResponse(
                PmStatus.READY, "Multiply Refined", "Defines overflow behavior.",
                List.of("Arithmetic"),
                List.of(new FunctionalRequirement("FR-1", "Multiply numbers and reject overflow", RequirementPriority.MUST_HAVE)),
                List.of("Fast"), List.of("FR-1: Overflow returns 400"),
                List.of("Overflow"), List.of(), List.of(), List.of());
        ArchitectResponse archNeedsPm = new ArchitectResponse(
                ArchitectStatus.NEEDS_CLARIFICATION, "Multiply", "Overflow rule missing",
                List.of("Java 21"), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                ClarificationTarget.PM, List.of("Specify overflow error handling."));
        ArchitectResponse archReady = readyArchitect();
        DeveloperResponse dev = completedDev(passingReport());
        TesterResponse tester = passedTester();

        when(pmAgentService.refine("Add multiply", "demo-repo", null)).thenReturn(pmInitial);
        when(techArchitectService.design(eq(pmInitial), eq("demo-repo"), isNull())).thenReturn(archNeedsPm);
        when(pmAgentService.refine(eq("Add multiply"), eq("demo-repo"), contains("Specify overflow error handling")))
                .thenReturn(pmRefined);
        when(techArchitectService.design(eq(pmRefined), eq("demo-repo"), isNull())).thenReturn(archReady);
        when(developerAgentService.implement(eq(archReady), eq("demo-repo"), isNull())).thenReturn(dev);
        when(testerAgentService.verify(eq(pmRefined), eq(archReady), eq(dev), eq("demo-repo"))).thenReturn(tester);

        PipelineResponse result = pipelineService.run("demo-repo", "Add multiply", 1);

        assertThat(result.pipelineStatus()).isEqualTo(PipelineStatus.COMPLETED);
        assertThat(result.executionTrace()).containsExactly(
                "validate_workspace", "validate_requirement", "pm_agent", "architect_agent",
                "pm_agent", "architect_agent",
                "developer_agent", "tester_agent", "create_pr");
    }

    @Test
    void pausesForUserWhenArchitectTargetIsUserAndResumesDirectlyAtArchitect() {
        PmResponse pm = readyPm();
        ArchitectResponse archNeedsUser = new ArchitectResponse(
                ArchitectStatus.NEEDS_CLARIFICATION, "Multiply", "Storage policy decision needed",
                List.of("Java 21"), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                ClarificationTarget.USER, List.of("Should results be persisted?"));
        ArchitectResponse archReady = readyArchitect();
        DeveloperResponse dev = completedDev(passingReport());
        TesterResponse tester = passedTester();

        when(pmAgentService.refine("Add multiply", "demo-repo", null)).thenReturn(pm);
        when(techArchitectService.design(eq(pm), eq("demo-repo"), isNull())).thenReturn(archNeedsUser);
        when(techArchitectService.design(eq(pm), eq("demo-repo"), contains("No persistence")))
                .thenReturn(archReady);
        when(developerAgentService.implement(eq(archReady), eq("demo-repo"), isNull())).thenReturn(dev);
        when(testerAgentService.verify(eq(pm), eq(archReady), eq(dev), eq("demo-repo"))).thenReturn(tester);

        PipelineResponse paused = pipelineService.run("demo-repo", "Add multiply", 1);

        assertThat(paused.pipelineStatus()).isEqualTo(PipelineStatus.NEEDS_CLARIFICATION);
        assertThat(paused.clarificationSource()).isEqualTo("ARCHITECT");
        assertThat(paused.clarificationQuestions()).containsExactly("Should results be persisted?");
        assertThat(paused.executionTrace()).containsExactly("validate_workspace", "validate_requirement", "pm_agent", "architect_agent");
        verifyNoInteractions(developerAgentService, testerAgentService, prManagementService);

        PipelineResponse resumed = pipelineService.resume(paused.runId(), "No persistence");

        assertThat(resumed.pipelineStatus()).isEqualTo(PipelineStatus.COMPLETED);
        assertThat(resumed.executionTrace()).containsExactly(
                "architect_agent", "developer_agent", "tester_agent", "create_pr");
    }

    @Test
    void rejectsResumeForUnknownRunId() {
        assertThatThrownBy(() -> pipelineService.resume("unknown-id", "Some answer"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No paused pipeline session");
    }

    @Test
    void routesTesterFailureReportBackToDeveloperAndCompletesAfterFix() {
        PmResponse pm = readyPm();
        ArchitectResponse arch = readyArchitect();
        DeveloperResponse devInitial = completedDev(passingReport());
        DeveloperResponse devFixed = completedDev(passingReport());
        TesterResponse testerFailed = failedTester();
        TesterResponse testerPassed = passedTester();

        when(pmAgentService.refine("Add multiply", "demo-repo", null)).thenReturn(pm);
        when(techArchitectService.design(eq(pm), eq("demo-repo"), isNull())).thenReturn(arch);
        when(developerAgentService.implement(eq(arch), eq("demo-repo"), isNull())).thenReturn(devInitial);
        when(developerAgentService.implement(eq(arch), eq("demo-repo"), contains("Overflow not rejected")))
                .thenReturn(devFixed);
        when(testerAgentService.verify(eq(pm), eq(arch), any(), eq("demo-repo")))
                .thenReturn(testerFailed, testerPassed);

        PipelineResponse result = pipelineService.run("demo-repo", "Add multiply", 1);

        assertThat(result.pipelineStatus()).isEqualTo(PipelineStatus.COMPLETED);
        assertThat(result.fixAttempts()).isEqualTo(1);
        assertThat(result.executionTrace()).containsExactly(
                "validate_workspace", "validate_requirement", "pm_agent", "architect_agent",
                "developer_agent", "tester_agent",
                "developer_agent", "tester_agent", "create_pr");
        verify(developerAgentService).implement(eq(arch), eq("demo-repo"), contains("Overflow not rejected"));
    }

    @Test
    void retriesDeveloperBuildFailureBeforeRunningTester() {
        PmResponse pm = readyPm();
        ArchitectResponse arch = readyArchitect();
        DeveloperResponse failedDev = completedDev(failingBuildReport());
        DeveloperResponse fixedDev = completedDev(passingReport());
        TesterResponse testerPassed = passedTester();

        when(pmAgentService.refine("Add multiply", "demo-repo", null)).thenReturn(pm);
        when(techArchitectService.design(eq(pm), eq("demo-repo"), isNull())).thenReturn(arch);
        when(developerAgentService.implement(eq(arch), eq("demo-repo"), isNull())).thenReturn(failedDev);
        when(developerAgentService.implement(eq(arch), eq("demo-repo"), contains("cannot find symbol")))
                .thenReturn(fixedDev);
        when(testerAgentService.verify(eq(pm), eq(arch), eq(fixedDev), eq("demo-repo"))).thenReturn(testerPassed);

        PipelineResponse result = pipelineService.run("demo-repo", "Add multiply", 1);

        assertThat(result.pipelineStatus()).isEqualTo(PipelineStatus.COMPLETED);
        assertThat(result.fixAttempts()).isEqualTo(1);
        assertThat(result.executionTrace()).containsExactly(
                "validate_workspace", "validate_requirement", "pm_agent", "architect_agent",
                "developer_agent", "developer_agent", "tester_agent", "create_pr");
    }

    @Test
    void stopsWithFailedVerificationWhenTesterRetryBudgetExhausted() {
        PmResponse pm = readyPm();
        ArchitectResponse arch = readyArchitect();
        DeveloperResponse dev = completedDev(passingReport());
        TesterResponse testerFailed = failedTester();

        when(pmAgentService.refine("Add multiply", "demo-repo", null)).thenReturn(pm);
        when(techArchitectService.design(eq(pm), eq("demo-repo"), isNull())).thenReturn(arch);
        when(developerAgentService.implement(eq(arch), eq("demo-repo"), any())).thenReturn(dev);
        when(developerAgentService.implement(eq(arch), eq("demo-repo"), isNull())).thenReturn(dev);
        when(testerAgentService.verify(eq(pm), eq(arch), eq(dev), eq("demo-repo"))).thenReturn(testerFailed);

        PipelineResponse result = pipelineService.run("demo-repo", "Add multiply", 1);

        assertThat(result.pipelineStatus()).isEqualTo(PipelineStatus.FAILED_VERIFICATION);
        assertThat(result.fixAttempts()).isEqualTo(1);
        assertThat(result.stopReason()).contains("Overflow not rejected");
        verifyNoInteractions(prManagementService);
    }

    @Test
    void failsFastWhenWorkspaceDoesNotExist() {
        when(workspaceService.resolveWorkspace("missing"))
                .thenThrow(new WorkspaceNotFoundException("Workspace not found: missing"));

        assertThatThrownBy(() -> pipelineService.run("missing", "Add feature", 1))
                .isInstanceOf(WorkspaceNotFoundException.class);

        verifyNoInteractions(pmAgentService, techArchitectService, developerAgentService, testerAgentService);
    }

    @Test
    void rejectsOffTopicRequirementBeforeCallingPmAgent() {
        when(requirementGateService.evaluate("demo-repo", "what is docker?"))
                .thenReturn(RequirementGateResult.reject(
                        Verdict.OFF_TOPIC, Category.GENERAL_QA,
                        "General conceptual question unrelated to modifying the workspace.",
                        "Add a Dockerfile for this Spring Boot project."));

        PipelineResponse result = pipelineService.run("demo-repo", "what is docker?", 1);

        assertThat(result.pipelineStatus()).isEqualTo(PipelineStatus.REJECTED);
        assertThat(result.stopReason()).contains("General conceptual question").contains("Dockerfile");
        assertThat(result.executionTrace()).containsExactly("validate_workspace", "validate_requirement");
        verifyNoInteractions(pmAgentService, techArchitectService, developerAgentService, testerAgentService, prManagementService);
    }

    @Test
    void rejectsWhenPmAgentBackupGuardrailReturnsRejected() {
        PmResponse rejectedPm = new PmResponse(
                PmStatus.REJECTED, "Out of Scope Request",
                "This asks for general trivia rather than a workspace change.",
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        when(pmAgentService.refine("tell me a joke about docker", "demo-repo", null)).thenReturn(rejectedPm);

        PipelineResponse result = pipelineService.run("demo-repo", "tell me a joke about docker", 1);

        assertThat(result.pipelineStatus()).isEqualTo(PipelineStatus.REJECTED);
        assertThat(result.stopReason()).contains("general trivia");
        assertThat(result.executionTrace()).containsExactly("validate_workspace", "validate_requirement", "pm_agent");
        verifyNoInteractions(techArchitectService, developerAgentService, testerAgentService, prManagementService);
    }

    @Test
    void routesProjectQuestionDirectlyToExplainerAgentWithoutRunningSdlc() {
        when(requirementGateService.evaluate("demo-repo", "Explain how AddController works"))
                .thenReturn(RequirementGateResult.explain("User wants an explanation of the workspace codebase."));
        ExplainerResponse explanation = new ExplainerResponse(
                "AddController",
                "Handles POST /api/add and calls AddService.",
                List.of("src/main/java/com/codepilot/AddController.java"),
                List.of());
        when(explainerAgentService.explain("Explain how AddController works", "demo-repo"))
                .thenReturn(explanation);

        PipelineResponse result = pipelineService.run("demo-repo", "Explain how AddController works", 1);

        assertThat(result.pipelineStatus()).isEqualTo(PipelineStatus.EXPLAINED);
        assertThat(result.explainerResponse()).isEqualTo(explanation);
        assertThat(result.executionTrace()).containsExactly("validate_workspace", "validate_requirement", "explainer_agent");
        verifyNoInteractions(pmAgentService, techArchitectService, developerAgentService, testerAgentService, prManagementService);
    }

    @Test
    void exposesMermaidGraphRepresentationWithAllNodes() {
        String mermaid = pipelineService.getGraphDiagram();
        assertThat(mermaid)
                .contains("validate_workspace")
                .contains("validate_requirement")
                .contains("explainer_agent")
                .contains("pm_agent")
                .contains("architect_agent")
                .contains("developer_agent")
                .contains("tester_agent")
                .contains("create_pr");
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
                List.of("Add multiply method"), List.of("Test multiply"), List.of());
    }

    private static DeveloperResponse completedDev(VerificationReport report) {
        return new DeveloperResponse(
                DeveloperStatus.COMPLETED, "Multiply", "Implemented multiply",
                "C:/workspace/demo-repo",
                List.of(new GeneratedFile("src/main/java/CalcService.java", "java", "class CalcService {}", "Service")),
                List.of(new GeneratedFile("src/test/java/CalcServiceTest.java", "java", "class CalcServiceTest {}", "Test")),
                List.of("mvn test"), List.of("FR-1"), List.of(), List.of(), report);
    }

    private static TesterResponse passedTester() {
        return new TesterResponse(
                TesterStatus.PASSED, "Multiply", "Independent tests added and full suite passed.",
                "C:/workspace/demo-repo",
                List.of(new TestCaseSpec("TC-1", "FR-1", "Multiply positive numbers", "UNIT", "Returns exact product")),
                List.of("src/test/java/CalcServiceTest.java"),
                List.of(), List.of(), List.of(), List.of(), passingReport());
    }

    private static TesterResponse failedTester() {
        return new TesterResponse(
                TesterStatus.FAILED, "Multiply", "Missing edge-case test failed.",
                "C:/workspace/demo-repo",
                List.of(new TestCaseSpec("TC-2", "FR-1", "Reject overflow", "BOUNDARY", "Throws ArithmeticException")),
                List.of("src/test/java/CalcServiceTest.java"),
                List.of("Overflow check missing"),
                List.of(),
                List.of(new FailureReport(
                        "CalcServiceEdgeTest#rejectsOverflow",
                        "src/main/java/CalcService.java",
                        "Overflow not rejected",
                        "Use Math.multiplyExact or BigDecimal range check",
                        "FR-1")),
                List.of(),
                failingTestReport());
    }

    private static VerificationReport passingReport() {
        return new VerificationReport(
                true, true, 0, List.of(),
                true, true, 4, 4, 0, 0, 0, List.of(),
                false, false, List.of(), List.of("run_build", "run_tests"));
    }

    private static VerificationReport failingBuildReport() {
        return new VerificationReport(
                true, false, 1, List.of("[ERROR] cannot find symbol: method multiply()"),
                false, false, 0, 0, 0, 0, 0, List.of(),
                false, false, List.of(), List.of("run_build"));
    }

    private static VerificationReport failingTestReport() {
        return new VerificationReport(
                false, false, 0, List.of(),
                true, false, 4, 3, 1, 0, 0, List.of("CalcServiceEdgeTest#rejectsOverflow: expected exception"),
                false, false, List.of(), List.of("run_tests", "get_test_results"));
    }
}
