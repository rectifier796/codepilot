package com.codepilot.graph;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bsc.langgraph4j.state.AgentState;
import org.bsc.langgraph4j.state.Channel;
import org.bsc.langgraph4j.state.Channels;

/**
 * Shared LangGraph4j state flowing across all nodes of the CodePilot delivery pipeline.
 * Complex response objects are stored as JSON strings so the state remains serializable
 * with LangGraph4j's default state serializer and checkpointers.
 */
public class CodePilotState extends AgentState {

    public static final String RUN_ID = "runId";
    public static final String WORKSPACE_ID = "workspaceId";
    public static final String REQUIREMENT = "requirement";
    public static final String RESUME_AT = "resumeAt";
    public static final String PM_CLARIFICATION_CONTEXT = "pmClarificationContext";
    public static final String ARCHITECT_CLARIFICATION_CONTEXT = "architectClarificationContext";
    public static final String PM_REVISIONS = "pmRevisions";
    public static final String MAX_FIX_ATTEMPTS = "maxFixAttempts";
    public static final String FIX_ATTEMPTS = "fixAttempts";
    public static final String FIX_FEEDBACK = "fixFeedback";
    public static final String GATE_ALLOWED = "gateAllowed";
    public static final String GATE_ROUTE = "gateRoute";
    public static final String EXPLAINER_RESPONSE_JSON = "explainerResponseJson";
    public static final String PM_RESPONSE_JSON = "pmResponseJson";
    public static final String PM_STATUS = "pmStatus";
    public static final String ARCHITECT_RESPONSE_JSON = "architectResponseJson";
    public static final String ARCHITECT_STATUS = "architectStatus";
    public static final String ARCHITECT_CLARIFICATION_TARGET = "architectClarificationTarget";
    public static final String DEVELOPER_RESPONSE_JSON = "developerResponseJson";
    public static final String DEVELOPER_STATUS = "developerStatus";
    public static final String TESTER_RESPONSE_JSON = "testerResponseJson";
    public static final String TESTER_STATUS = "testerStatus";
    public static final String PR_RESULT_JSON = "prResultJson";
    public static final String PIPELINE_STATUS = "pipelineStatus";
    public static final String STOP_REASON = "stopReason";
    public static final String CLARIFICATION_SOURCE = "clarificationSource";
    public static final String CLARIFICATION_QUESTIONS_JSON = "clarificationQuestionsJson";
    public static final String EXECUTION_TRACE = "executionTrace";

    public static final Map<String, Channel<?>> SCHEMA = Map.of(
            EXECUTION_TRACE, Channels.appenderWithDuplicate(ArrayList::new)
    );

    public CodePilotState(Map<String, Object> initData) {
        super(initData);
    }

    public String runId() {
        return this.<String>value(RUN_ID).orElse("");
    }

    public String workspaceId() {
        return this.<String>value(WORKSPACE_ID).orElse("");
    }

    public String requirement() {
        return this.<String>value(REQUIREMENT).orElse("");
    }

    public String resumeAt() {
        return this.<String>value(RESUME_AT).orElse("");
    }

    public String pmClarificationContext() {
        return this.<String>value(PM_CLARIFICATION_CONTEXT).orElse("");
    }

    public String architectClarificationContext() {
        return this.<String>value(ARCHITECT_CLARIFICATION_CONTEXT).orElse("");
    }

    public int pmRevisions() {
        return this.<Integer>value(PM_REVISIONS).orElse(0);
    }

    public int maxFixAttempts() {
        return this.<Integer>value(MAX_FIX_ATTEMPTS).orElse(1);
    }

    public int fixAttempts() {
        return this.<Integer>value(FIX_ATTEMPTS).orElse(0);
    }

    public String fixFeedback() {
        return this.<String>value(FIX_FEEDBACK).orElse("");
    }

    public boolean gateAllowed() {
        return this.<Boolean>value(GATE_ALLOWED).orElse(true);
    }

    public String gateRoute() {
        return this.<String>value(GATE_ROUTE).orElse(gateAllowed() ? "allow" : "reject");
    }

    public Optional<String> explainerResponseJson() {
        return value(EXPLAINER_RESPONSE_JSON);
    }

    public Optional<String> pmResponseJson() {
        return value(PM_RESPONSE_JSON);
    }

    public String pmStatus() {
        return this.<String>value(PM_STATUS).orElse("");
    }

    public Optional<String> architectResponseJson() {
        return value(ARCHITECT_RESPONSE_JSON);
    }

    public String architectStatus() {
        return this.<String>value(ARCHITECT_STATUS).orElse("");
    }

    public String architectClarificationTarget() {
        return this.<String>value(ARCHITECT_CLARIFICATION_TARGET).orElse("");
    }

    public Optional<String> developerResponseJson() {
        return value(DEVELOPER_RESPONSE_JSON);
    }

    public String developerStatus() {
        return this.<String>value(DEVELOPER_STATUS).orElse("");
    }

    public Optional<String> testerResponseJson() {
        return value(TESTER_RESPONSE_JSON);
    }

    public String testerStatus() {
        return this.<String>value(TESTER_STATUS).orElse("");
    }

    public Optional<String> prResultJson() {
        return value(PR_RESULT_JSON);
    }

    public String pipelineStatus() {
        return this.<String>value(PIPELINE_STATUS).orElse("");
    }

    public String stopReason() {
        return this.<String>value(STOP_REASON).orElse("");
    }

    public String clarificationSource() {
        return this.<String>value(CLARIFICATION_SOURCE).orElse("");
    }

    public Optional<String> clarificationQuestionsJson() {
        return value(CLARIFICATION_QUESTIONS_JSON);
    }

    public List<String> executionTrace() {
        return this.<List<String>>value(EXECUTION_TRACE).orElseGet(List::of);
    }
}
