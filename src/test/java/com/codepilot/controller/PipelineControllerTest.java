package com.codepilot.controller;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codepilot.exception.WorkspaceNotFoundException;
import com.codepilot.graph.CodePilotPipelineService;
import com.codepilot.model.PipelineResponse;
import com.codepilot.model.PipelineStatus;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(PipelineController.class)
class PipelineControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private CodePilotPipelineService pipelineService;

    @Test
    void runExecutesPipelineAndReturnsStructuredResponse() throws Exception {
        PipelineResponse response = new PipelineResponse(
                PipelineStatus.COMPLETED,
                "demo-repo",
                null, null, null,
                0,
                "",
                List.of("validate_workspace", "pm_agent", "architect_agent", "developer_agent"));

        when(pipelineService.run("demo-repo", "Add multiply endpoint", 1)).thenReturn(response);

        mockMvc.perform(post("/api/v1/pipeline/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"workspaceId\": \"demo-repo\", \"requirement\": \"Add multiply endpoint\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pipelineStatus").value("COMPLETED"))
                .andExpect(jsonPath("$.workspaceId").value("demo-repo"))
                .andExpect(jsonPath("$.executionTrace[0]").value("validate_workspace"))
                .andExpect(jsonPath("$.executionTrace[3]").value("developer_agent"));
    }

    @Test
    void runReturns400OnMissingWorkspaceOrInvalidMaxFixAttempts() throws Exception {
        mockMvc.perform(post("/api/v1/pipeline/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requirement\": \"Add feature\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));

        mockMvc.perform(post("/api/v1/pipeline/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"workspaceId\": \"demo-repo\", \"requirement\": \"Add feature\", \"maxFixAttempts\": 9}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));

        verifyNoInteractions(pipelineService);
    }

    @Test
    void runReturns404WhenWorkspaceNotFound() throws Exception {
        when(pipelineService.run("missing", "Add feature", 1))
                .thenThrow(new WorkspaceNotFoundException("Workspace not found: missing"));

        mockMvc.perform(post("/api/v1/pipeline/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"workspaceId\": \"missing\", \"requirement\": \"Add feature\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("WORKSPACE_NOT_FOUND"));
    }

    @Test
    void resumeReturnsPipelineResponseAndValidatesInput() throws Exception {
        PipelineResponse resumed = new PipelineResponse(
                PipelineStatus.COMPLETED,
                "demo-repo",
                null, null, null,
                0,
                "",
                List.of("pm_agent", "architect_agent", "developer_agent", "tester_agent", "create_pr"));

        when(pipelineService.resume("run-123", "Use JWT tokens")).thenReturn(resumed);

        mockMvc.perform(post("/api/v1/pipeline/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"runId\": \"run-123\", \"answer\": \"Use JWT tokens\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pipelineStatus").value("COMPLETED"));

        mockMvc.perform(post("/api/v1/pipeline/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"runId\": \"\", \"answer\": \"Use JWT\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));
    }

    @Test
    void graphReturnsMermaidDiagram() throws Exception {
        when(pipelineService.getGraphDiagram()).thenReturn("flowchart TD\n  pm_agent --> architect_agent");

        mockMvc.perform(get("/api/v1/pipeline/graph"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_PLAIN))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("pm_agent --> architect_agent")));
    }
}
