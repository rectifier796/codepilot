package com.codepilot.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codepilot.exception.InvalidTesterResponseException;
import com.codepilot.exception.WorkspaceNotFoundException;
import com.codepilot.model.TesterResponse;
import com.codepilot.model.TesterResponse.TestCaseSpec;
import com.codepilot.model.TesterStatus;
import com.codepilot.service.TesterAgentService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(TesterAgentController.class)
class TesterAgentControllerTest {

    private static final String VALID_BODY = """
            {
              "pmResponse": {
                "status": "READY",
                "featureName": "Multiply",
                "summary": "Multiply two numbers."
              },
              "architectResponse": {
                "status": "READY",
                "featureName": "Multiply",
                "architectureSummary": "Stateless service."
              },
              "developerResponse": {
                "status": "COMPLETED",
                "featureName": "Multiply",
                "summary": "Implemented multiply."
              }
            }
            """;

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private TesterAgentService testerAgentService;

    @Test
    void verifyReturnsTesterResponseForWorkspace() throws Exception {
        TesterResponse response = new TesterResponse(
                TesterStatus.PASSED, "Multiply", "All independent tests pass.",
                "C:/workspace/demo-repo",
                List.of(new TestCaseSpec("TC-1", "FR-1", "Multiply positives", "UNIT", "Returns product")),
                List.of("CalcTest.java"), List.of(), List.of(), List.of(), List.of(), null);

        when(testerAgentService.verify(any(), any(), any(), eq("demo-repo"))).thenReturn(response);

        mockMvc.perform(post("/api/v1/tester/verify")
                        .param("workspaceId", "demo-repo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PASSED"))
                .andExpect(jsonPath("$.independentTestCases[0].id").value("TC-1"));
    }

    @Test
    void verifyReturns400WhenWorkspaceIdIsMissing() throws Exception {
        mockMvc.perform(post("/api/v1/tester/verify")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));

        verifyNoInteractions(testerAgentService);
    }

    @Test
    void verifyReturns404WhenWorkspaceNotFound() throws Exception {
        when(testerAgentService.verify(any(), any(), any(), eq("missing")))
                .thenThrow(new WorkspaceNotFoundException("Workspace not found: missing"));

        mockMvc.perform(post("/api/v1/tester/verify")
                        .param("workspaceId", "missing")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("WORKSPACE_NOT_FOUND"));
    }

    @Test
    void verifyReturns502WhenTesterReturnsInvalidResponse() throws Exception {
        when(testerAgentService.verify(any(), any(), any(), eq("demo-repo")))
                .thenThrow(new InvalidTesterResponseException("FAILED response must include at least one actionable failure report."));

        mockMvc.perform(post("/api/v1/tester/verify")
                        .param("workspaceId", "demo-repo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("INVALID_AGENT_RESPONSE"));
    }
}
