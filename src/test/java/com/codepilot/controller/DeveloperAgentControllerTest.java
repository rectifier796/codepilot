package com.codepilot.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codepilot.exception.InvalidDeveloperResponseException;
import com.codepilot.exception.WorkspaceNotFoundException;
import com.codepilot.model.DeveloperResponse;
import com.codepilot.model.DeveloperResponse.GeneratedFile;
import com.codepilot.model.DeveloperResponse.VerificationReport;
import com.codepilot.model.DeveloperStatus;
import com.codepilot.service.DeveloperAgentService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(DeveloperAgentController.class)
class DeveloperAgentControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private DeveloperAgentService developerAgentService;

    @Test
    void implementReturnsGeneratedFilesTestsAndOutputDirectoryForWorkspace() throws Exception {
        DeveloperResponse response = new DeveloperResponse(
                DeveloperStatus.COMPLETED,
                "Java Array Sum Method",
                "Generated ArrayMath utility and unit tests.",
                "C:/projects/CodePilot/workspace/demo-repo",
                List.of(new GeneratedFile("src/main/java/ArrayMath.java", "java", "class ArrayMath {}", "Sum utility")),
                List.of(new GeneratedFile("src/test/java/ArrayMathTest.java", "java", "class ArrayMathTest {}", "Unit tests")),
                List.of("mvn test"),
                List.of("FR-1: Implemented in ArrayMath"),
                List.of(),
                List.of(),
                new VerificationReport(
                        true, true, 0, List.of(),
                        true, true, 5, 5, 0, 0, 0, List.of(),
                        false, false, List.of(),
                        List.of("run_build", "run_tests"))
        );

        when(developerAgentService.implement(any(), eq("demo-repo"))).thenReturn(response);

        mockMvc.perform(post("/api/v1/developer/implement")
                        .param("workspaceId", "demo-repo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "READY",
                                  "featureName": "Java Array Sum Method",
                                  "architectureSummary": "Stateless utility class.",
                                  "techStack": ["Java 21"],
                                  "components": [
                                    {"name": "ArrayMath", "type": "UTILITY", "responsibility": "Sum array", "dependencies": []}
                                  ],
                                  "apiContracts": [],
                                  "dataModels": [],
                                  "technicalDecisions": [],
                                  "implementationPlan": ["Implement ArrayMath.sum"],
                                  "testingStrategy": ["Test empty and normal arrays"],
                                  "risksAndMitigations": []
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.outputDirectory").value("C:/projects/CodePilot/workspace/demo-repo"))
                .andExpect(jsonPath("$.files[0].path").value("src/main/java/ArrayMath.java"))
                .andExpect(jsonPath("$.testFiles[0].path").value("src/test/java/ArrayMathTest.java"))
                .andExpect(jsonPath("$.verificationReport.buildSucceeded").value(true))
                .andExpect(jsonPath("$.verificationReport.totalTests").value(5))
                .andExpect(jsonPath("$.verificationReport.passedTests").value(5));
    }

    @Test
    void implementReturns400WhenWorkspaceIdQueryParamIsMissing() throws Exception {
        mockMvc.perform(post("/api/v1/developer/implement")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "READY",
                                  "featureName": "Array Sum",
                                  "architectureSummary": "Stateless utility"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));

        verifyNoInteractions(developerAgentService);
    }

    @Test
    void implementReturns400WhenArchitectureMissingRequiredFields() throws Exception {
        mockMvc.perform(post("/api/v1/developer/implement")
                        .param("workspaceId", "demo-repo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "READY",
                                  "featureName": "  ",
                                  "architectureSummary": "Summary"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));

        verifyNoInteractions(developerAgentService);
    }

    @Test
    void implementReturns404WhenWorkspaceNotFound() throws Exception {
        when(developerAgentService.implement(any(), eq("missing")))
                .thenThrow(new WorkspaceNotFoundException("Workspace not found: missing"));

        mockMvc.perform(post("/api/v1/developer/implement")
                        .param("workspaceId", "missing")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "READY",
                                  "featureName": "Array Sum",
                                  "architectureSummary": "Stateless utility"
                                }
                                """))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("WORKSPACE_NOT_FOUND"));
    }

    @Test
    void implementReturns502WhenLlmProducesInvalidCodeOutput() throws Exception {
        when(developerAgentService.implement(any(), eq("demo-repo")))
                .thenThrow(new InvalidDeveloperResponseException("COMPLETED response must include at least one generated source file."));

        mockMvc.perform(post("/api/v1/developer/implement")
                        .param("workspaceId", "demo-repo")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "READY",
                                  "featureName": "Array Sum",
                                  "architectureSummary": "Stateless utility"
                                }
                                """))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("INVALID_AGENT_RESPONSE"));
    }
}
