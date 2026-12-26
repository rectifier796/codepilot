package com.codepilot.graph;

import static org.bsc.langgraph4j.StateGraph.END;
import static org.bsc.langgraph4j.StateGraph.START;
import static org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async;
import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;

import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.ArchitectStatus;
import com.codepilot.model.ClarificationTarget;
import com.codepilot.model.DeveloperResponse;
import com.codepilot.model.DeveloperResponse.VerificationReport;
import com.codepilot.model.DeveloperStatus;
import com.codepilot.model.ExplainerResponse;
import com.codepilot.model.PipelineResponse;
import com.codepilot.model.PipelineStatus;
import com.codepilot.model.PmResponse;
import com.codepilot.model.PmStatus;
import com.codepilot.model.PrResult;
import com.codepilot.model.RequirementGateResult;
import com.codepilot.model.TesterResponse;
import com.codepilot.model.TesterResponse.FailureReport;
import com.codepilot.model.TesterStatus;
import com.codepilot.observability.AgentObservationHelper;
import com.codepilot.service.DeveloperAgentService;
import com.codepilot.service.ExplainerAgentService;
import com.codepilot.service.PmAgentService;
import com.codepilot.service.PrManagementService;
import com.codepilot.service.RequirementGateService;
import com.codepilot.service.TechArchitectService;
import com.codepilot.service.TesterAgentService;
import com.codepilot.service.WorkspaceService;
import io.micrometer.observation.ObservationRegistry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphInput;
import org.bsc.langgraph4j.GraphRepresentation;
import org.bsc.langgraph4j.GraphRunnerException;
import org.bsc.langgraph4j.GraphStateException;
import org.bsc.langgraph4j.RunnableConfig;
import org.bsc.langgraph4j.StateGraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Orchestrates the end-to-end CodePilot multi-agent delivery pipeline using LangGraph4j:
 * validate_workspace -> pm_agent -> architect_agent -> developer_agent <-> tester_agent -> create_pr
 * Supports:
 * - Interactive user clarification loops for both PM and Architect agents (resumed via runId + answer only).
 * - Autonomous Architect -> PM clarification loop when Architect sets clarificationTarget = PM.
 * - Developer <-> Tester retry loop until tests pass or retry limit is reached.
 */
@Service
public class CodePilotPipelineService {

    private static final Logger LOG = LoggerFactory.getLogger(CodePilotPipelineService.class);

    static final String NODE_VALIDATE_WORKSPACE = "validate_workspace";
    static final String NODE_VALIDATE_REQUIREMENT = "validate_requirement";
    static final String NODE_EXPLAINER_AGENT = "explainer_agent";
    static final String NODE_PM_AGENT = "pm_agent";
    static final String NODE_ARCHITECT_AGENT = "architect_agent";
    static final String NODE_DEVELOPER_AGENT = "developer_agent";
    static final String NODE_TESTER_AGENT = "tester_agent";
    static final String NODE_CREATE_PR = "create_pr";

    private static final int MAX_ARCHITECT_TO_PM_REVISIONS = 2;

    private final WorkspaceService workspaceService;
    private final RequirementGateService requirementGateService;
    private final ExplainerAgentService explainerAgentService;
    private final PmAgentService pmAgentService;
    private final TechArchitectService techArchitectService;
    private final DeveloperAgentService developerAgentService;
    private final TesterAgentService testerAgentService;
    private final PrManagementService prManagementService;
    private final ObjectMapper objectMapper;
    private final ObservationRegistry observationRegistry;
    private final CompiledGraph<CodePilotState> compiledGraph;
    private final Map<String, Consumer<PipelineEvent>> activeListeners = new ConcurrentHashMap<>();
    private final Map<String, PendingSession> pendingSessions = new ConcurrentHashMap<>();

    @Autowired
    public CodePilotPipelineService(
            WorkspaceService workspaceService,
            RequirementGateService requirementGateService,
            ExplainerAgentService explainerAgentService,
            PmAgentService pmAgentService,
            TechArchitectService techArchitectService,
            DeveloperAgentService developerAgentService,
            TesterAgentService testerAgentService,
            PrManagementService prManagementService,
            ObjectMapper objectMapper,
            ObservationRegistry observationRegistry) {
        this.workspaceService = workspaceService;
        this.requirementGateService = requirementGateService;
        this.explainerAgentService = explainerAgentService;
        this.pmAgentService = pmAgentService;
        this.techArchitectService = techArchitectService;
        this.developerAgentService = developerAgentService;
        this.testerAgentService = testerAgentService;
        this.prManagementService = prManagementService;
        this.objectMapper = objectMapper;
        this.observationRegistry = observationRegistry != null ? observationRegistry : ObservationRegistry.NOOP;
        this.compiledGraph = buildGraph();
    }

    public CodePilotPipelineService(
            WorkspaceService workspaceService,
            RequirementGateService requirementGateService,
            ExplainerAgentService explainerAgentService,
            PmAgentService pmAgentService,
            TechArchitectService techArchitectService,
            DeveloperAgentService developerAgentService,
            TesterAgentService testerAgentService,
            PrManagementService prManagementService,
            ObjectMapper objectMapper) {
        this(workspaceService, requirementGateService, explainerAgentService, pmAgentService,
                techArchitectService, developerAgentService, testerAgentService, prManagementService,
                objectMapper, ObservationRegistry.NOOP);
    }

    public CodePilotPipelineService(
            WorkspaceService workspaceService,
            RequirementGateService requirementGateService,
            PmAgentService pmAgentService,
            TechArchitectService techArchitectService,
            DeveloperAgentService developerAgentService,
            TesterAgentService testerAgentService,
            PrManagementService prManagementService,
            ObjectMapper objectMapper) {
        this(workspaceService, requirementGateService, null, pmAgentService, techArchitectService,
                developerAgentService, testerAgentService, prManagementService, objectMapper);
    }

    public CodePilotPipelineService(
            WorkspaceService workspaceService,
            PmAgentService pmAgentService,
            TechArchitectService techArchitectService,
            DeveloperAgentService developerAgentService,
            TesterAgentService testerAgentService,
            PrManagementService prManagementService,
            ObjectMapper objectMapper) {
        this(workspaceService, null, null, pmAgentService, techArchitectService, developerAgentService,
                testerAgentService, prManagementService, objectMapper);
    }

    /**
     * Executes the full LangGraph4j workflow for the given workspace and requirement.
     */
    public PipelineResponse run(String workspaceId, String requirement, int maxFixAttempts) {
        return run(workspaceId, requirement, maxFixAttempts, null);
    }

    /**
     * Executes the full LangGraph4j workflow while streaming live progress events to {@code listener}.
     */
    public PipelineResponse run(
            String workspaceId,
            String requirement,
            int maxFixAttempts,
            Consumer<PipelineEvent> listener) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new IllegalArgumentException("Workspace ID cannot be empty.");
        }
        if (requirement == null || requirement.isBlank()) {
            throw new IllegalArgumentException("Requirement cannot be empty.");
        }
        int clampedAttempts = Math.max(0, Math.min(3, maxFixAttempts));
        String runId = UUID.randomUUID().toString();

        Map<String, Object> initialState = new HashMap<>();
        initialState.put(CodePilotState.RUN_ID, runId);
        initialState.put(CodePilotState.WORKSPACE_ID, workspaceId.trim());
        initialState.put(CodePilotState.REQUIREMENT, requirement.trim());
        initialState.put(CodePilotState.RESUME_AT, "");
        initialState.put(CodePilotState.PM_CLARIFICATION_CONTEXT, "");
        initialState.put(CodePilotState.ARCHITECT_CLARIFICATION_CONTEXT, "");
        initialState.put(CodePilotState.PM_REVISIONS, 0);
        initialState.put(CodePilotState.MAX_FIX_ATTEMPTS, clampedAttempts);
        initialState.put(CodePilotState.FIX_ATTEMPTS, 0);
        initialState.put(CodePilotState.FIX_FEEDBACK, "");

        return executeGraph(runId, initialState, listener);
    }

    /**
     * Resumes a paused pipeline run using ONLY the user's clarification answer.
     */
    public PipelineResponse resume(String runId, String answer) {
        return resume(runId, answer, null);
    }

    /**
     * Resumes a paused pipeline run with live SSE progress streaming.
     */
    public PipelineResponse resume(String runId, String answer, Consumer<PipelineEvent> listener) {
        if (runId == null || runId.isBlank()) {
            throw new IllegalArgumentException("runId cannot be empty.");
        }
        if (answer == null || answer.isBlank()) {
            throw new IllegalArgumentException("Clarification answer cannot be empty.");
        }
        PendingSession session = pendingSessions.remove(runId.trim());
        if (session == null) {
            throw new IllegalArgumentException("No paused pipeline session found for runId: " + runId);
        }

        String formattedQa = formatClarificationEntry(session.lastQuestions(), answer.trim());

        Map<String, Object> initialState = new HashMap<>();
        initialState.put(CodePilotState.RUN_ID, session.runId());
        initialState.put(CodePilotState.WORKSPACE_ID, session.workspaceId());
        initialState.put(CodePilotState.REQUIREMENT, session.requirement());
        initialState.put(CodePilotState.RESUME_AT, session.resumeAt());
        initialState.put(CodePilotState.MAX_FIX_ATTEMPTS, session.maxFixAttempts());
        initialState.put(CodePilotState.FIX_ATTEMPTS, 0);
        initialState.put(CodePilotState.FIX_FEEDBACK, "");
        initialState.put(CodePilotState.PM_REVISIONS, session.pmRevisions());

        if ("ARCHITECT".equals(session.resumeAt())) {
            String combinedArchCtx = appendContext(session.architectClarificationContext(), formattedQa);
            initialState.put(CodePilotState.PM_RESPONSE_JSON, session.pmResponseJson());
            initialState.put(CodePilotState.PM_STATUS, PmStatus.READY.name());
            initialState.put(CodePilotState.PM_CLARIFICATION_CONTEXT, session.pmClarificationContext());
            initialState.put(CodePilotState.ARCHITECT_CLARIFICATION_CONTEXT, combinedArchCtx);
        } else {
            String combinedPmCtx = appendContext(session.pmClarificationContext(), formattedQa);
            initialState.put(CodePilotState.PM_CLARIFICATION_CONTEXT, combinedPmCtx);
            initialState.put(CodePilotState.ARCHITECT_CLARIFICATION_CONTEXT, session.architectClarificationContext());
        }

        return executeGraph(session.runId(), initialState, listener);
    }

    /**
     * Returns the LangGraph4j pipeline topology formatted as a Mermaid diagram.
     */
    public String getGraphDiagram() {
        return compiledGraph.getGraph(GraphRepresentation.Type.MERMAID, "CodePilot Pipeline").content();
    }

    private PipelineResponse executeGraph(
            String runId, Map<String, Object> initialState, Consumer<PipelineEvent> listener) {
        if (listener != null) {
            activeListeners.put(runId, listener);
        }

        CodePilotState finalState;
        try {
            String workspaceId = String.valueOf(initialState.getOrDefault(CodePilotState.WORKSPACE_ID, ""));
            String requirement = String.valueOf(initialState.getOrDefault(CodePilotState.REQUIREMENT, ""));
            finalState = AgentObservationHelper.observePipeline(
                    observationRegistry,
                    runId,
                    workspaceId,
                    requirement,
                    () -> compiledGraph.invoke(GraphInput.args(initialState), RunnableConfig.builder().build())
                            .orElseThrow(() -> new IllegalStateException("LangGraph4j pipeline returned no final state.")));
        } catch (RuntimeException ex) {
            throw unwrapIfKnown(ex);
        } finally {
            activeListeners.remove(runId);
        }

        PmResponse pmResponse = readJson(finalState.pmResponseJson().orElse(null), PmResponse.class);
        ArchitectResponse architectResponse = readJson(finalState.architectResponseJson().orElse(null), ArchitectResponse.class);
        DeveloperResponse developerResponse = readJson(finalState.developerResponseJson().orElse(null), DeveloperResponse.class);
        TesterResponse testerResponse = readJson(finalState.testerResponseJson().orElse(null), TesterResponse.class);
        PrResult prResult = readJson(finalState.prResultJson().orElse(null), PrResult.class);
        ExplainerResponse explainerResponse = readJson(finalState.explainerResponseJson().orElse(null), ExplainerResponse.class);
        List<String> questions = readStringList(finalState.clarificationQuestionsJson().orElse(null));
        String clarificationSource = finalState.clarificationSource().isBlank() ? null : finalState.clarificationSource();

        PipelineStatus status = finalState.pipelineStatus().isBlank()
                ? PipelineStatus.FAILED_VERIFICATION
                : PipelineStatus.valueOf(finalState.pipelineStatus());

        if (status == PipelineStatus.NEEDS_CLARIFICATION && clarificationSource != null) {
            pendingSessions.put(runId, new PendingSession(
                    runId,
                    finalState.workspaceId(),
                    finalState.requirement(),
                    clarificationSource,
                    finalState.pmResponseJson().orElse(null),
                    finalState.pmClarificationContext(),
                    finalState.architectClarificationContext(),
                    finalState.pmRevisions(),
                    finalState.maxFixAttempts(),
                    questions
            ));
        } else {
            pendingSessions.remove(runId);
        }

        return new PipelineResponse(
                runId,
                status,
                finalState.workspaceId(),
                pmResponse,
                architectResponse,
                developerResponse,
                testerResponse,
                prResult,
                finalState.fixAttempts(),
                finalState.stopReason(),
                clarificationSource,
                questions,
                finalState.executionTrace(),
                explainerResponse);
    }

    private CompiledGraph<CodePilotState> buildGraph() {
        try {
            StateGraph<CodePilotState> graph = new StateGraph<>(CodePilotState.SCHEMA, CodePilotState::new);

            graph.addNode(NODE_VALIDATE_WORKSPACE, observedNode(NODE_VALIDATE_WORKSPACE, "span", this::validateWorkspaceNode));
            graph.addNode(NODE_VALIDATE_REQUIREMENT, observedNode(NODE_VALIDATE_REQUIREMENT, "guardrail", this::validateRequirementNode));
            graph.addNode(NODE_EXPLAINER_AGENT, observedNode(NODE_EXPLAINER_AGENT, "agent", this::explainerAgentNode));
            graph.addNode(NODE_PM_AGENT, observedNode(NODE_PM_AGENT, "agent", this::pmAgentNode));
            graph.addNode(NODE_ARCHITECT_AGENT, observedNode(NODE_ARCHITECT_AGENT, "agent", this::architectAgentNode));
            graph.addNode(NODE_DEVELOPER_AGENT, observedNode(NODE_DEVELOPER_AGENT, "agent", this::developerAgentNode));
            graph.addNode(NODE_TESTER_AGENT, observedNode(NODE_TESTER_AGENT, "agent", this::testerAgentNode));
            graph.addNode(NODE_CREATE_PR, observedNode(NODE_CREATE_PR, "span", this::createPrNode));

            graph.addConditionalEdges(
                    START,
                    edge_async(this::routeFromStart),
                    Map.of(
                            "validate", NODE_VALIDATE_WORKSPACE,
                            "pm", NODE_PM_AGENT,
                            "architect", NODE_ARCHITECT_AGENT));

            graph.addEdge(NODE_VALIDATE_WORKSPACE, NODE_VALIDATE_REQUIREMENT);

            graph.addConditionalEdges(
                    NODE_VALIDATE_REQUIREMENT,
                    edge_async(this::routeAfterRequirementGate),
                    Map.of(
                            "allow", NODE_PM_AGENT,
                            "explain", NODE_EXPLAINER_AGENT,
                            "reject", END));

            graph.addEdge(NODE_EXPLAINER_AGENT, END);

            graph.addConditionalEdges(
                    NODE_PM_AGENT,
                    edge_async(this::routeAfterPm),
                    Map.of(
                            "continue", NODE_ARCHITECT_AGENT,
                            "stop", END));

            graph.addConditionalEdges(
                    NODE_ARCHITECT_AGENT,
                    edge_async(this::routeAfterArchitect),
                    Map.of(
                            "continue", NODE_DEVELOPER_AGENT,
                            "pm_clarify", NODE_PM_AGENT,
                            "stop", END));

            graph.addConditionalEdges(
                    NODE_DEVELOPER_AGENT,
                    edge_async(this::routeAfterDeveloper),
                    Map.of(
                            "test", NODE_TESTER_AGENT,
                            "retry", NODE_DEVELOPER_AGENT,
                            "done", END));

            graph.addConditionalEdges(
                    NODE_TESTER_AGENT,
                    edge_async(this::routeAfterTester),
                    Map.of(
                            "pr", NODE_CREATE_PR,
                            "retry", NODE_DEVELOPER_AGENT,
                            "done", END));

            graph.addEdge(NODE_CREATE_PR, END);

            return graph.compile();
        } catch (GraphStateException ex) {
            throw new IllegalStateException("Failed to build LangGraph4j CodePilot pipeline.", ex);
        }
    }

    private org.bsc.langgraph4j.action.AsyncNodeAction<CodePilotState> observedNode(
            String nodeName,
            String observationType,
            java.util.function.Function<CodePilotState, Map<String, Object>> action) {
        return node_async(state -> AgentObservationHelper.observeNode(
                observationRegistry,
                nodeName,
                state.workspaceId(),
                observationType,
                () -> action.apply(state)));
    }

    private String routeFromStart(CodePilotState state) {
        if ("ARCHITECT".equals(state.resumeAt()) && state.pmResponseJson().isPresent()) {
            return "architect";
        }
        if ("PM".equals(state.resumeAt())) {
            return "pm";
        }
        return "validate";
    }

    private Map<String, Object> validateWorkspaceNode(CodePilotState state) {
        String workspaceId = state.workspaceId();
        Consumer<PipelineEvent> listener = activeListeners.get(state.runId());
        long start = System.currentTimeMillis();
        emit(listener, PipelineEvent.of("node_started", NODE_VALIDATE_WORKSPACE,
                "Validating workspace \"" + workspaceId + "\"..."));
        LOG.info("[LangGraph] node={} workspaceId={}", NODE_VALIDATE_WORKSPACE, workspaceId);
        workspaceService.resolveWorkspace(workspaceId);
        long durationMs = System.currentTimeMillis() - start;
        emit(listener, PipelineEvent.of("node_completed", NODE_VALIDATE_WORKSPACE,
                "Workspace verified.",
                Map.of("durationMs", durationMs, "status", "READY")));
        return Map.of(CodePilotState.EXECUTION_TRACE, List.of(NODE_VALIDATE_WORKSPACE));
    }

    private Map<String, Object> validateRequirementNode(CodePilotState state) {
        Consumer<PipelineEvent> listener = activeListeners.get(state.runId());
        long start = System.currentTimeMillis();
        emit(listener, PipelineEvent.of("node_started", NODE_VALIDATE_REQUIREMENT,
                "Validating that this is an actionable software requirement..."));
        LOG.info("[LangGraph] node={} workspaceId={}", NODE_VALIDATE_REQUIREMENT, state.workspaceId());

        if (requirementGateService == null) {
            long durationMs = System.currentTimeMillis() - start;
            emit(listener, PipelineEvent.of("node_completed", NODE_VALIDATE_REQUIREMENT,
                    "Requirement accepted.",
                    Map.of("durationMs", durationMs, "status", "READY")));
            return Map.of(
                    CodePilotState.GATE_ALLOWED, true,
                    CodePilotState.EXECUTION_TRACE, List.of(NODE_VALIDATE_REQUIREMENT));
        }

        RequirementGateResult gate = requirementGateService.evaluate(state.workspaceId(), state.requirement());
        long durationMs = System.currentTimeMillis() - start;

        if (gate.isExplanation() && explainerAgentService != null) {
            emit(listener, PipelineEvent.of("node_completed", NODE_VALIDATE_REQUIREMENT,
                    "Project question detected — routing to Explainer Agent.",
                    Map.of(
                            "durationMs", durationMs,
                            "status", "READY",
                            "route", "explain",
                            "summary", "Project explanation query (skipping SDLC pipeline)."
                    )));
            return Map.of(
                    CodePilotState.GATE_ALLOWED, false,
                    CodePilotState.GATE_ROUTE, "explain",
                    CodePilotState.EXECUTION_TRACE, List.of(NODE_VALIDATE_REQUIREMENT));
        }

        if (!gate.isAllowed()) {
            String stopMessage = gate.reason()
                    + (gate.suggestion() != null && !gate.suggestion().isBlank()
                            ? "\nSuggestion: " + gate.suggestion() : "");
            emit(listener, PipelineEvent.of("node_completed", NODE_VALIDATE_REQUIREMENT,
                    gate.reason(),
                    Map.of(
                            "durationMs", durationMs,
                            "status", "REJECTED",
                            "summary", stopMessage,
                            "category", gate.category() != null ? gate.category().name() : ""
                    )));
            return Map.of(
                    CodePilotState.GATE_ALLOWED, false,
                    CodePilotState.GATE_ROUTE, "reject",
                    CodePilotState.PIPELINE_STATUS, PipelineStatus.REJECTED.name(),
                    CodePilotState.STOP_REASON, stopMessage,
                    CodePilotState.EXECUTION_TRACE, List.of(NODE_VALIDATE_REQUIREMENT));
        }

        emit(listener, PipelineEvent.of("node_completed", NODE_VALIDATE_REQUIREMENT,
                gate.reason(),
                Map.of(
                        "durationMs", durationMs,
                        "status", "READY",
                        "route", "allow",
                        "summary", "Valid requirement (" + gate.category() + ")."
                )));
        return Map.of(
                CodePilotState.GATE_ALLOWED, true,
                CodePilotState.GATE_ROUTE, "allow",
                CodePilotState.EXECUTION_TRACE, List.of(NODE_VALIDATE_REQUIREMENT));
    }

    private Map<String, Object> explainerAgentNode(CodePilotState state) {
        Consumer<PipelineEvent> listener = activeListeners.get(state.runId());
        long start = System.currentTimeMillis();
        emit(listener, PipelineEvent.of("node_started", NODE_EXPLAINER_AGENT,
                "Explainer Agent is reading the workspace to answer your question..."));
        LOG.info("[LangGraph] node={} workspaceId={}", NODE_EXPLAINER_AGENT, state.workspaceId());

        ExplainerResponse response;
        try (PipelineEventBus.Scope ignored = PipelineEventBus.bind(listener, NODE_EXPLAINER_AGENT)) {
            response = explainerAgentService.explain(state.requirement(), state.workspaceId());
        }
        long durationMs = System.currentTimeMillis() - start;

        emit(listener, PipelineEvent.of("node_completed", NODE_EXPLAINER_AGENT,
                response.title(),
                Map.of(
                        "durationMs", durationMs,
                        "status", "READY",
                        "summary", response.title()
                )));

        return Map.of(
                CodePilotState.EXPLAINER_RESPONSE_JSON, objectMapper.writeValueAsString(response),
                CodePilotState.PIPELINE_STATUS, PipelineStatus.EXPLAINED.name(),
                CodePilotState.STOP_REASON, "",
                CodePilotState.EXECUTION_TRACE, List.of(NODE_EXPLAINER_AGENT));
    }

    private String routeAfterRequirementGate(CodePilotState state) {
        return state.gateRoute();
    }

    private Map<String, Object> pmAgentNode(CodePilotState state) {
        Consumer<PipelineEvent> listener = activeListeners.get(state.runId());
        long start = System.currentTimeMillis();
        String pmCtx = state.pmClarificationContext();
        boolean hasContext = !pmCtx.isBlank();
        emit(listener, PipelineEvent.of("node_started", NODE_PM_AGENT,
                hasContext
                        ? "PM Agent is refining the specification using the provided clarifications..."
                        : "PM Agent is inspecting the workspace and refining requirements..."));
        LOG.info("[LangGraph] node={} workspaceId={} hasClarifications={}", NODE_PM_AGENT, state.workspaceId(), hasContext);
        PmResponse response;
        try (PipelineEventBus.Scope ignored = PipelineEventBus.bind(listener, NODE_PM_AGENT)) {
            response = pmAgentService.refine(
                    state.requirement(),
                    state.workspaceId(),
                    hasContext ? pmCtx : null);
        }
        long durationMs = System.currentTimeMillis() - start;

        List<String> questions = response.clarificationQuestions() != null
                ? response.clarificationQuestions() : List.of();
        Map<String, Object> updates = new HashMap<>();
        updates.put(CodePilotState.PM_RESPONSE_JSON, objectMapper.writeValueAsString(response));
        updates.put(CodePilotState.PM_STATUS, response.status().name());
        updates.put(CodePilotState.EXECUTION_TRACE, List.of(NODE_PM_AGENT));
        if (response.status() == PmStatus.REJECTED) {
            updates.put(CodePilotState.PIPELINE_STATUS, PipelineStatus.REJECTED.name());
            updates.put(CodePilotState.CLARIFICATION_SOURCE, "");
            updates.put(CodePilotState.CLARIFICATION_QUESTIONS_JSON, "[]");
            updates.put(CodePilotState.STOP_REASON, response.summary());
        } else if (response.status() != PmStatus.READY) {
            updates.put(CodePilotState.PIPELINE_STATUS, PipelineStatus.NEEDS_CLARIFICATION.name());
            updates.put(CodePilotState.CLARIFICATION_SOURCE, "PM");
            updates.put(CodePilotState.CLARIFICATION_QUESTIONS_JSON, objectMapper.writeValueAsString(questions));
            updates.put(CodePilotState.STOP_REASON, "PM Agent needs clarification before continuing.");
        } else {
            updates.put(CodePilotState.CLARIFICATION_SOURCE, "");
            updates.put(CodePilotState.CLARIFICATION_QUESTIONS_JSON, "[]");
            updates.put(CodePilotState.STOP_REASON, "");
        }
        emit(listener, PipelineEvent.of("node_completed", NODE_PM_AGENT,
                response.featureName() + " — " + response.summary(),
                Map.of(
                        "durationMs", durationMs,
                        "status", response.status().name(),
                        "featureName", response.featureName(),
                        "summary", response.summary(),
                        "clarificationSource", response.status() == PmStatus.NEEDS_CLARIFICATION ? "PM" : "",
                        "clarificationQuestions", questions
                )));
        return updates;
    }

    private Map<String, Object> architectAgentNode(CodePilotState state) {
        Consumer<PipelineEvent> listener = activeListeners.get(state.runId());
        long start = System.currentTimeMillis();
        String archCtx = state.architectClarificationContext();
        boolean hasContext = !archCtx.isBlank();
        emit(listener, PipelineEvent.of("node_started", NODE_ARCHITECT_AGENT,
                hasContext
                        ? "Tech Architect is updating the blueprint with your clarifications..."
                        : "Tech Architect is analyzing the codebase and designing the blueprint..."));
        LOG.info("[LangGraph] node={} workspaceId={} hasClarifications={}", NODE_ARCHITECT_AGENT, state.workspaceId(), hasContext);
        PmResponse pmResponse = readJson(state.pmResponseJson().orElseThrow(), PmResponse.class);
        ArchitectResponse response;
        try (PipelineEventBus.Scope ignored = PipelineEventBus.bind(listener, NODE_ARCHITECT_AGENT)) {
            response = techArchitectService.design(
                    pmResponse,
                    state.workspaceId(),
                    hasContext ? archCtx : null);
        }
        long durationMs = System.currentTimeMillis() - start;

        List<String> questions = response.clarificationQuestions() != null
                ? response.clarificationQuestions() : List.of();
        Map<String, Object> updates = new HashMap<>();
        updates.put(CodePilotState.ARCHITECT_RESPONSE_JSON, objectMapper.writeValueAsString(response));
        updates.put(CodePilotState.ARCHITECT_STATUS, response.status().name());
        updates.put(CodePilotState.EXECUTION_TRACE, List.of(NODE_ARCHITECT_AGENT));

        if (response.status() != ArchitectStatus.READY) {
            ClarificationTarget target = response.clarificationTarget() != null
                    ? response.clarificationTarget() : ClarificationTarget.USER;
            updates.put(CodePilotState.ARCHITECT_CLARIFICATION_TARGET, target.name());

            if (target == ClarificationTarget.PM && state.pmRevisions() < MAX_ARCHITECT_TO_PM_REVISIONS) {
                String pmFeedback = formatArchitectToPmFeedback(questions);
                updates.put(CodePilotState.PM_CLARIFICATION_CONTEXT,
                        appendContext(state.pmClarificationContext(), pmFeedback));
                updates.put(CodePilotState.PM_REVISIONS, state.pmRevisions() + 1);
                updates.put(CodePilotState.CLARIFICATION_SOURCE, "PM");
                updates.put(CodePilotState.CLARIFICATION_QUESTIONS_JSON, objectMapper.writeValueAsString(questions));
                emit(listener, PipelineEvent.of("retry", NODE_ARCHITECT_AGENT,
                        "Architect asked PM Agent to refine missing specification details.",
                        Map.of(
                                "durationMs", durationMs,
                                "target", "PM",
                                "revision", state.pmRevisions() + 1,
                                "questions", questions
                        )));
                return updates;
            }

            // Escalate to USER (either target == USER, or Architect->PM revision cap reached).
            updates.put(CodePilotState.PIPELINE_STATUS, PipelineStatus.NEEDS_CLARIFICATION.name());
            updates.put(CodePilotState.CLARIFICATION_SOURCE, "ARCHITECT");
            updates.put(CodePilotState.CLARIFICATION_QUESTIONS_JSON, objectMapper.writeValueAsString(questions));
            updates.put(CodePilotState.STOP_REASON, "Tech Architect Agent needs your clarification before implementation.");
        } else {
            updates.put(CodePilotState.ARCHITECT_CLARIFICATION_TARGET, "");
            updates.put(CodePilotState.CLARIFICATION_SOURCE, "");
            updates.put(CodePilotState.CLARIFICATION_QUESTIONS_JSON, "[]");
            updates.put(CodePilotState.STOP_REASON, "");
        }

        emit(listener, PipelineEvent.of("node_completed", NODE_ARCHITECT_AGENT,
                response.architectureSummary(),
                Map.of(
                        "durationMs", durationMs,
                        "status", response.status().name(),
                        "summary", response.architectureSummary(),
                        "clarificationSource", response.status() != ArchitectStatus.READY ? "ARCHITECT" : "",
                        "clarificationQuestions", questions
                )));
        return updates;
    }

    private Map<String, Object> developerAgentNode(CodePilotState state) {
        Consumer<PipelineEvent> listener = activeListeners.get(state.runId());
        String feedback = state.fixFeedback();
        boolean isRetry = !feedback.isBlank();
        int fixAttempts = isRetry ? state.fixAttempts() + 1 : state.fixAttempts();
        int attemptNumber = fixAttempts + 1;
        long start = System.currentTimeMillis();
        emit(listener, PipelineEvent.of("node_started", NODE_DEVELOPER_AGENT,
                isRetry
                        ? "Developer Agent retrying (attempt " + attemptNumber + ") to fix reported failures..."
                        : "Developer Agent is implementing changes and running build & tests...",
                Map.of("attempt", attemptNumber, "retry", isRetry)));
        LOG.info("[LangGraph] node={} workspaceId={} attempt={}", NODE_DEVELOPER_AGENT, state.workspaceId(), attemptNumber);

        ArchitectResponse architectResponse = readJson(state.architectResponseJson().orElseThrow(), ArchitectResponse.class);
        DeveloperResponse response;
        try (PipelineEventBus.Scope ignored = PipelineEventBus.bind(listener, NODE_DEVELOPER_AGENT)) {
            response = developerAgentService.implement(
                    architectResponse,
                    state.workspaceId(),
                    isRetry ? feedback : null
            );
        }
        long durationMs = System.currentTimeMillis() - start;

        Map<String, Object> updates = new HashMap<>();
        updates.put(CodePilotState.DEVELOPER_RESPONSE_JSON, objectMapper.writeValueAsString(response));
        updates.put(CodePilotState.DEVELOPER_STATUS, response.status().name());
        updates.put(CodePilotState.FIX_ATTEMPTS, fixAttempts);
        updates.put(CodePilotState.EXECUTION_TRACE, List.of(NODE_DEVELOPER_AGENT));

        if (response.status() == DeveloperStatus.BLOCKED) {
            updates.put(CodePilotState.PIPELINE_STATUS, PipelineStatus.BLOCKED.name());
            updates.put(CodePilotState.STOP_REASON, "Developer Agent reported blockers.");
            updates.put(CodePilotState.FIX_FEEDBACK, "");
            emit(listener, PipelineEvent.of("node_completed", NODE_DEVELOPER_AGENT,
                    "Developer Agent reported blockers.",
                    Map.of("durationMs", durationMs, "status", "BLOCKED", "summary", response.summary())));
            return updates;
        }

        VerificationReport report = response.verificationReport();
        if (isVerificationSuccessful(report)) {
            updates.put(CodePilotState.PIPELINE_STATUS, PipelineStatus.COMPLETED.name());
            updates.put(CodePilotState.STOP_REASON, "");
            updates.put(CodePilotState.FIX_FEEDBACK, "");
            emit(listener, PipelineEvent.of("node_completed", NODE_DEVELOPER_AGENT,
                    response.summary(),
                    Map.of("durationMs", durationMs, "status", "READY", "summary", response.summary())));
        } else {
            String failureSummary = formatVerificationFailures(report);
            if (fixAttempts < state.maxFixAttempts()) {
                updates.put(CodePilotState.FIX_FEEDBACK, failureSummary);
                updates.put(CodePilotState.PIPELINE_STATUS, PipelineStatus.FAILED_VERIFICATION.name());
                updates.put(CodePilotState.STOP_REASON, "Developer verification failed; retrying Developer Agent.");
                emit(listener, PipelineEvent.of("retry", NODE_DEVELOPER_AGENT,
                        "Build/tests failed — retrying Developer Agent.",
                        Map.of(
                                "durationMs", durationMs,
                                "attempt", attemptNumber,
                                "maxFixAttempts", state.maxFixAttempts(),
                                "reason", failureSummary
                        )));
            } else {
                updates.put(CodePilotState.FIX_FEEDBACK, "");
                updates.put(CodePilotState.PIPELINE_STATUS, PipelineStatus.FAILED_VERIFICATION.name());
                updates.put(CodePilotState.STOP_REASON, failureSummary);
                emit(listener, PipelineEvent.of("node_completed", NODE_DEVELOPER_AGENT,
                        "Verification did not pass after retries.",
                        Map.of("durationMs", durationMs, "status", "FAILED_VERIFICATION", "summary", response.summary())));
            }
        }
        return updates;
    }

    private Map<String, Object> testerAgentNode(CodePilotState state) {
        Consumer<PipelineEvent> listener = activeListeners.get(state.runId());
        long start = System.currentTimeMillis();
        emit(listener, PipelineEvent.of("node_started", NODE_TESTER_AGENT,
                "Tester Agent is designing independent tests, reviewing coverage, and running the full suite..."));
        LOG.info("[LangGraph] node={} workspaceId={} fixAttempts={}", NODE_TESTER_AGENT, state.workspaceId(), state.fixAttempts());

        PmResponse pmResponse = readJson(state.pmResponseJson().orElseThrow(), PmResponse.class);
        ArchitectResponse architectResponse = readJson(state.architectResponseJson().orElseThrow(), ArchitectResponse.class);
        DeveloperResponse developerResponse = readJson(state.developerResponseJson().orElseThrow(), DeveloperResponse.class);

        TesterResponse response;
        try (PipelineEventBus.Scope ignored = PipelineEventBus.bind(listener, NODE_TESTER_AGENT)) {
            response = testerAgentService.verify(pmResponse, architectResponse, developerResponse, state.workspaceId());
        }
        long durationMs = System.currentTimeMillis() - start;

        Map<String, Object> updates = new HashMap<>();
        updates.put(CodePilotState.TESTER_RESPONSE_JSON, objectMapper.writeValueAsString(response));
        updates.put(CodePilotState.TESTER_STATUS, response.status().name());
        updates.put(CodePilotState.EXECUTION_TRACE, List.of(NODE_TESTER_AGENT));

        if (response.status() == TesterStatus.BLOCKED) {
            updates.put(CodePilotState.PIPELINE_STATUS, PipelineStatus.BLOCKED.name());
            updates.put(CodePilotState.STOP_REASON, "Tester Agent reported blockers.");
            updates.put(CodePilotState.FIX_FEEDBACK, "");
            emit(listener, PipelineEvent.of("node_completed", NODE_TESTER_AGENT,
                    "Tester Agent reported blockers.",
                    Map.of("durationMs", durationMs, "status", "BLOCKED", "summary", response.summary())));
            return updates;
        }

        if (isTesterVerificationSuccessful(response)) {
            updates.put(CodePilotState.PIPELINE_STATUS, PipelineStatus.COMPLETED.name());
            updates.put(CodePilotState.STOP_REASON, "");
            updates.put(CodePilotState.FIX_FEEDBACK, "");
            emit(listener, PipelineEvent.of("node_completed", NODE_TESTER_AGENT,
                    response.summary(),
                    Map.of("durationMs", durationMs, "status", "PASSED", "summary", response.summary())));
        } else {
            String feedback = formatTesterFailureFeedback(response);
            if (state.fixAttempts() < state.maxFixAttempts()) {
                updates.put(CodePilotState.FIX_FEEDBACK, feedback);
                updates.put(CodePilotState.PIPELINE_STATUS, PipelineStatus.FAILED_VERIFICATION.name());
                updates.put(CodePilotState.STOP_REASON, "Tester Agent found failures; routing back to Developer Agent.");
                emit(listener, PipelineEvent.of("retry", NODE_TESTER_AGENT,
                        "Tester Agent found failures — sending failure report to Developer Agent.",
                        Map.of(
                                "durationMs", durationMs,
                                "attempt", state.fixAttempts() + 1,
                                "maxFixAttempts", state.maxFixAttempts(),
                                "reason", feedback
                        )));
            } else {
                updates.put(CodePilotState.FIX_FEEDBACK, "");
                updates.put(CodePilotState.PIPELINE_STATUS, PipelineStatus.FAILED_VERIFICATION.name());
                updates.put(CodePilotState.STOP_REASON, feedback);
                emit(listener, PipelineEvent.of("node_completed", NODE_TESTER_AGENT,
                        "Tests failed after reaching retry limit.",
                        Map.of("durationMs", durationMs, "status", "FAILED_VERIFICATION", "summary", response.summary())));
            }
        }
        return updates;
    }

    private Map<String, Object> createPrNode(CodePilotState state) {
        Consumer<PipelineEvent> listener = activeListeners.get(state.runId());
        long start = System.currentTimeMillis();
        emit(listener, PipelineEvent.of("node_started", NODE_CREATE_PR,
                "Creating feature branch, pushing changes, and opening GitHub Pull Request..."));
        LOG.info("[LangGraph] node={} workspaceId={}", NODE_CREATE_PR, state.workspaceId());

        PmResponse pmResponse = readJson(state.pmResponseJson().orElse(null), PmResponse.class);
        ArchitectResponse architectResponse = readJson(state.architectResponseJson().orElse(null), ArchitectResponse.class);
        DeveloperResponse developerResponse = readJson(state.developerResponseJson().orElse(null), DeveloperResponse.class);
        TesterResponse testerResponse = readJson(state.testerResponseJson().orElse(null), TesterResponse.class);

        PrResult prResult = prManagementService.createPullRequest(
                state.workspaceId(), pmResponse, architectResponse, developerResponse, testerResponse);
        long durationMs = System.currentTimeMillis() - start;

        String uiStatus = prResult.created() ? "CREATED" : prResult.status();
        emit(listener, PipelineEvent.of("node_completed", NODE_CREATE_PR,
                prResult.created() && prResult.prUrl() != null
                        ? "PR #" + prResult.prNumber() + ": " + prResult.title()
                        : prResult.message(),
                Map.of(
                        "durationMs", durationMs,
                        "status", uiStatus,
                        "summary", prResult.created() ? prResult.title() : prResult.message(),
                        "prUrl", prResult.prUrl() != null ? prResult.prUrl() : "",
                        "branchName", prResult.branchName() != null ? prResult.branchName() : ""
                )));

        return Map.of(
                CodePilotState.PR_RESULT_JSON, objectMapper.writeValueAsString(prResult),
                CodePilotState.EXECUTION_TRACE, List.of(NODE_CREATE_PR)
        );
    }

    private String routeAfterPm(CodePilotState state) {
        return PmStatus.READY.name().equals(state.pmStatus()) ? "continue" : "stop";
    }

    private String routeAfterArchitect(CodePilotState state) {
        if (ArchitectStatus.READY.name().equals(state.architectStatus())) {
            return "continue";
        }
        if (ClarificationTarget.PM.name().equals(state.architectClarificationTarget())
                && !PipelineStatus.NEEDS_CLARIFICATION.name().equals(state.pipelineStatus())) {
            return "pm_clarify";
        }
        return "stop";
    }

    private String routeAfterDeveloper(CodePilotState state) {
        if (DeveloperStatus.BLOCKED.name().equals(state.developerStatus())) {
            return "done";
        }
        if (PipelineStatus.COMPLETED.name().equals(state.pipelineStatus())) {
            return "test";
        }
        if (!state.fixFeedback().isBlank() && state.fixAttempts() < state.maxFixAttempts()) {
            return "retry";
        }
        return "done";
    }

    private String routeAfterTester(CodePilotState state) {
        if (TesterStatus.BLOCKED.name().equals(state.testerStatus())) {
            return "done";
        }
        if (PipelineStatus.COMPLETED.name().equals(state.pipelineStatus())) {
            return "pr";
        }
        if (!state.fixFeedback().isBlank() && state.fixAttempts() < state.maxFixAttempts()) {
            return "retry";
        }
        return "done";
    }

    private static boolean isVerificationSuccessful(VerificationReport report) {
        if (report == null) {
            return false;
        }
        boolean buildOk = report.buildAttempted() && report.buildSucceeded();
        boolean testsOk = !report.testsAttempted() || report.testsSucceeded();
        return buildOk && testsOk;
    }

    private static boolean isTesterVerificationSuccessful(TesterResponse response) {
        if (response.status() != TesterStatus.PASSED) {
            return false;
        }
        VerificationReport report = response.testExecutionReport();
        if (report == null) {
            return false;
        }
        boolean buildOk = !report.buildAttempted() || report.buildSucceeded();
        boolean testsOk = report.testsAttempted() && report.testsSucceeded()
                && report.failedTests() == 0 && report.errorTests() == 0;
        return buildOk && testsOk;
    }

    private static String formatVerificationFailures(VerificationReport report) {
        if (report == null) {
            return "Developer Agent did not produce a verification report.";
        }
        StringBuilder sb = new StringBuilder();
        if (!report.buildAttempted()) {
            sb.append("Build was not executed (call run_build).\n");
        } else if (!report.buildSucceeded()) {
            sb.append("Build failed with ").append(report.buildErrorCount()).append(" error(s):\n");
            for (String error : report.buildErrors()) {
                sb.append("- ").append(error).append("\n");
            }
        }
        if (report.testsAttempted() && !report.testsSucceeded()) {
            sb.append("Tests failed (passed=")
                    .append(report.passedTests())
                    .append(", failures=")
                    .append(report.failedTests())
                    .append(", errors=")
                    .append(report.errorTests())
                    .append("):\n");
            for (String detail : report.failedTestDetails()) {
                sb.append("- ").append(detail).append("\n");
            }
        }
        String result = sb.toString().trim();
        return result.isEmpty() ? "Build or test verification did not pass." : result;
    }

    private static String formatTesterFailureFeedback(TesterResponse response) {
        StringBuilder sb = new StringBuilder("Tester Agent reported verification failures:\n");
        if (response.failureReports() != null && !response.failureReports().isEmpty()) {
            for (FailureReport failure : response.failureReports()) {
                sb.append("- Test: ").append(failure.testName())
                        .append(" | Location: ").append(failure.suspectedLocation())
                        .append(" | Root cause: ").append(failure.rootCause())
                        .append(" | Suggested fix: ").append(failure.suggestedFix());
                if (failure.relatedRequirement() != null && !failure.relatedRequirement().isBlank()) {
                    sb.append(" | Requirement: ").append(failure.relatedRequirement());
                }
                sb.append("\n");
            }
        }
        VerificationReport report = response.testExecutionReport();
        if (report != null && (!report.testsAttempted() || !report.testsSucceeded()
                || (report.buildAttempted() && !report.buildSucceeded()))) {
            sb.append(formatVerificationFailures(report)).append("\n");
        }
        return sb.toString().trim();
    }

    private static String formatClarificationEntry(List<String> questions, String answer) {
        StringBuilder sb = new StringBuilder("Questions asked:\n");
        for (int i = 0; i < questions.size(); i++) {
            sb.append(i + 1).append(". ").append(questions.get(i)).append("\n");
        }
        sb.append("User answer:\n").append(answer);
        return sb.toString();
    }

    private static String formatArchitectToPmFeedback(List<String> questions) {
        StringBuilder sb = new StringBuilder("Tech Architect requested specification clarifications from PM:\n");
        for (int i = 0; i < questions.size(); i++) {
            sb.append(i + 1).append(". ").append(questions.get(i)).append("\n");
        }
        return sb.toString().trim();
    }

    private static String appendContext(String existing, String addition) {
        if (existing == null || existing.isBlank()) {
            return addition;
        }
        return existing + "\n\n---\n\n" + addition;
    }

    private static void emit(Consumer<PipelineEvent> listener, PipelineEvent event) {
        if (listener == null || event == null) {
            return;
        }
        try {
            listener.accept(event);
        } catch (Exception ignored) {
            // Client disconnects must not interrupt active pipeline work.
        }
    }

    private <T> T readJson(String json, Class<T> type) {
        if (json == null || json.isBlank()) {
            return null;
        }
        return objectMapper.readValue(json, type);
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        String[] arr = objectMapper.readValue(json, String[].class);
        return arr == null ? List.of() : Arrays.asList(arr);
    }

    private static RuntimeException unwrapIfKnown(RuntimeException ex) {
        Throwable current = ex;
        for (int depth = 0; depth < 10 && current != null; depth++) {
            Throwable cause = current.getCause();
            if (cause == null || cause == current) {
                break;
            }
            if (cause instanceof RuntimeException runtimeCause
                    && !(cause instanceof CompletionException)
                    && !(cause instanceof GraphRunnerException)) {
                return runtimeCause;
            }
            current = cause;
        }
        return ex;
    }

    private record PendingSession(
            String runId,
            String workspaceId,
            String requirement,
            String resumeAt,
            String pmResponseJson,
            String pmClarificationContext,
            String architectClarificationContext,
            int pmRevisions,
            int maxFixAttempts,
            List<String> lastQuestions
    ) {
    }
}
