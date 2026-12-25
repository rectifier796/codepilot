package com.codepilot.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codepilot.exception.InvalidArchitectResponseException;
import com.codepilot.exception.WorkspaceNotFoundException;
import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.ArchitectResponse.ComponentDesign;
import com.codepilot.model.ArchitectStatus;
import com.codepilot.service.TechArchitectService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(TechArchitectController.class)
class TechArchitectControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private TechArchitectService techArchitectService;

    @Test
    void designReturnsArchitectureForWorkspace() throws Exception {
        ArchitectResponse response = new ArchitectResponse(
                ArchitectStatus.READY,
                "Password Reset",
                "Uses existing auth module.",
                List.of("Java 21"),
                List.of(new ComponentDesign("PasswordResetService", "SERVICE", "Issues reset tokens", List.of())),
                List.of(),
                List.of(),
                List.of(),
                List.of("Add PasswordResetService"),
                List.of("Test token expiration"),
                List.of()
        );

        when(techArchitectService.design(any(), eq("demo-repo"))).thenReturn(response);

        mockMvc.perform(post("/api/v1/architect/design")
                        .param("workspaceId", "demo-repo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "READY",
                                  "featureName": "Password Reset",
                                  "summary": "Add password reset flow.",
                                  "businessGoals": ["Self-service recovery"],
                                  "functionalRequirements": [
                                    {"id": "FR-1", "description": "Send reset token", "priority": "MUST_HAVE"}
                                  ],
                                  "nonFunctionalRequirements": ["Token expires in 15m"],
                                  "acceptanceCriteria": ["FR-1: Valid email sends token"],
                                  "edgeCases": ["Unknown email"],
                                  "assumptions": [],
                                  "outOfScope": [],
                                  "clarificationQuestions": []
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.featureName").value("Password Reset"))
                .andExpect(jsonPath("$.components[0].name").value("PasswordResetService"));
    }

    @Test
    void designReturns400WhenWorkspaceIdQueryParamIsMissing() throws Exception {
        mockMvc.perform(post("/api/v1/architect/design")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "READY",
                                  "featureName": "Password Reset",
                                  "summary": "Add password reset flow."
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));

        verifyNoInteractions(techArchitectService);
    }

    @Test
    void designReturns400WhenPmSpecMissingRequiredFields() throws Exception {
        mockMvc.perform(post("/api/v1/architect/design")
                        .param("workspaceId", "demo-repo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "READY",
                                  "featureName": "  ",
                                  "summary": "Sum array"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));

        verifyNoInteractions(techArchitectService);
    }

    @Test
    void designReturns404WhenWorkspaceNotFound() throws Exception {
        when(techArchitectService.design(any(), eq("missing")))
                .thenThrow(new WorkspaceNotFoundException("Workspace not found: missing"));

        mockMvc.perform(post("/api/v1/architect/design")
                        .param("workspaceId", "missing")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "READY",
                                  "featureName": "Password Reset",
                                  "summary": "Add password reset flow."
                                }
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("WORKSPACE_NOT_FOUND"));
    }

    @Test
    void designReturns502WhenArchitectLlmProducesInvalidOutput() throws Exception {
        when(techArchitectService.design(any(), eq("demo-repo")))
                .thenThrow(new InvalidArchitectResponseException("READY architecture must include at least one component."));

        mockMvc.perform(post("/api/v1/architect/design")
                        .param("workspaceId", "demo-repo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "READY",
                                  "featureName": "Array Sum",
                                  "summary": "Sum array"
                                }
                                """))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("INVALID_AGENT_RESPONSE"));
    }
}
