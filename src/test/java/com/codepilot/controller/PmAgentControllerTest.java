package com.codepilot.controller;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codepilot.exception.InvalidPmResponseException;
import com.codepilot.exception.WorkspaceNotFoundException;
import com.codepilot.model.PmResponse;
import com.codepilot.model.PmResponse.FunctionalRequirement;
import com.codepilot.model.PmStatus;
import com.codepilot.model.RequirementPriority;
import com.codepilot.service.PmAgentService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(PmAgentController.class)
class PmAgentControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PmAgentService pmAgentService;

    @Test
    void refineReturnsStructuredPrdForWorkspace() throws Exception {
        PmResponse response = new PmResponse(
                PmStatus.READY,
                "URL Shortener",
                "Service to shorten URLs and track clicks.",
                List.of("Enable fast link sharing and analytics"),
                List.of(
                        new FunctionalRequirement("FR-1", "Create short link for a valid URL", RequirementPriority.MUST_HAVE),
                        new FunctionalRequirement("FR-2", "Redirect short code to original URL", RequirementPriority.MUST_HAVE)
                ),
                List.of("Redirect latency < 50ms p95"),
                List.of(
                        "FR-1: Valid HTTP/HTTPS URL returns unique short code",
                        "FR-2: Valid short code redirects with HTTP 302"
                ),
                List.of("Reject malformed or private-network URLs"),
                List.of("Links do not expire unless specified"),
                List.of("Custom billing plans"),
                List.of()
        );

        when(pmAgentService.refine("Build a URL shortener", "demo-repo")).thenReturn(response);

        mockMvc.perform(post("/api/v1/pm/refine")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requirement\": \"Build a URL shortener\", \"workspaceId\": \"demo-repo\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.featureName").value("URL Shortener"))
                .andExpect(jsonPath("$.functionalRequirements[0].id").value("FR-1"))
                .andExpect(jsonPath("$.functionalRequirements[0].priority").value("MUST_HAVE"));
    }

    @Test
    void refineReturns400OnMissingOrBlankWorkspaceId() throws Exception {
        mockMvc.perform(post("/api/v1/pm/refine")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requirement\": \"Build a URL shortener\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));

        mockMvc.perform(post("/api/v1/pm/refine")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requirement\": \"Build a URL shortener\", \"workspaceId\": \"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));

        verifyNoInteractions(pmAgentService);
    }

    @Test
    void refineReturns400OnBlankRequirementViaBeanValidation() throws Exception {
        mockMvc.perform(post("/api/v1/pm/refine")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requirement\": \"  \", \"workspaceId\": \"demo-repo\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));

        verifyNoInteractions(pmAgentService);
    }

    @Test
    void refineReturns404WhenWorkspaceNotFound() throws Exception {
        when(pmAgentService.refine("Add feature", "missing"))
                .thenThrow(new WorkspaceNotFoundException("Workspace not found: missing"));

        mockMvc.perform(post("/api/v1/pm/refine")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requirement\": \"Add feature\", \"workspaceId\": \"missing\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("WORKSPACE_NOT_FOUND"));
    }

    @Test
    void refineReturns502WhenLlmProducesInvalidResponse() throws Exception {
        when(pmAgentService.refine("Build a tracker", "demo-repo"))
                .thenThrow(new InvalidPmResponseException("READY response cannot contain unresolved clarification questions."));

        mockMvc.perform(post("/api/v1/pm/refine")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requirement\": \"Build a tracker\", \"workspaceId\": \"demo-repo\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("INVALID_AGENT_RESPONSE"));
    }

    @Test
    void refineReturns400OnMalformedJson() throws Exception {
        mockMvc.perform(post("/api/v1/pm/refine")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("MALFORMED_JSON"));
    }
}
