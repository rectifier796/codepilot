package com.codepilot.controller;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codepilot.exception.GitCloneException;
import com.codepilot.exception.WorkspaceAlreadyExistsException;
import com.codepilot.model.WorkspaceResponse;
import com.codepilot.service.WorkspaceService;
import com.codepilot.tools.WorkspaceRepositoryTools;
import com.codepilot.tools.WorkspaceRepositoryTools.FileContent;
import com.codepilot.tools.WorkspaceRepositoryTools.RepositoryStructure;
import com.codepilot.tools.WorkspaceToolFactory;
import com.codepilot.tools.WorkspaceToolFactory.DeveloperWorkspaceTools;
import com.codepilot.tools.WorkspaceWriteTools;
import com.codepilot.tools.WorkspaceWriteTools.WriteResult;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(WorkspaceController.class)
class WorkspaceControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private WorkspaceService workspaceService;

    @MockitoBean
    private WorkspaceToolFactory workspaceToolFactory;

    @Test
    void listReturnsAllWorkspaces() throws Exception {
        when(workspaceService.listWorkspaces()).thenReturn(List.of(
                new WorkspaceResponse("alpha", "/root/workspace/alpha", null, true),
                new WorkspaceResponse("beta", "/root/workspace/beta", null, false)));

        mockMvc.perform(get("/api/v1/workspaces"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("alpha"))
                .andExpect(jsonPath("$[0].cloned").value(true))
                .andExpect(jsonPath("$[1].name").value("beta"))
                .andExpect(jsonPath("$[1].cloned").value(false));
    }

    @Test
    void listFilesReadFileAndSaveFileDelegateToWorkspaceTools() throws Exception {
        WorkspaceRepositoryTools readTools = mock(WorkspaceRepositoryTools.class);
        WorkspaceWriteTools writeTools = mock(WorkspaceWriteTools.class);
        when(workspaceToolFactory.forWorkspace("demo")).thenReturn(readTools);
        when(workspaceToolFactory.developerToolsForWorkspace("demo"))
                .thenReturn(new DeveloperWorkspaceTools(Path.of("/root/workspace/demo"), readTools, writeTools, null));
        when(readTools.getRepositoryStructure(null, 10))
                .thenReturn(new RepositoryStructure(".", List.of("src/", "src/App.java"), false));
        when(readTools.readFile("src/App.java"))
                .thenReturn(new FileContent("src/App.java", "class App {}", 12, 1, false));
        when(writeTools.updateFile("src/App.java", "class App { int a; }"))
                .thenReturn(new WriteResult("src/App.java", "UPDATED", 20, "Updated file src/App.java"));

        mockMvc.perform(get("/api/v1/workspaces/demo/files"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entries[1]").value("src/App.java"));

        mockMvc.perform(get("/api/v1/workspaces/demo/files/content").param("path", "src/App.java"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").value("class App {}"));

        mockMvc.perform(put("/api/v1/workspaces/demo/files/content")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\": \"src/App.java\", \"content\": \"class App { int a; }\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.action").value("UPDATED"));
    }

    @Test
    void createReturns201ForBlankWorkspace() throws Exception {
        WorkspaceResponse response = new WorkspaceResponse("my-app", "/root/workspace/my-app", null, false);
        when(workspaceService.create("my-app", null)).thenReturn(response);

        mockMvc.perform(post("/api/v1/workspaces")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"my-app\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("my-app"))
                .andExpect(jsonPath("$.path").value("/root/workspace/my-app"))
                .andExpect(jsonPath("$.gitUrl").doesNotExist())
                .andExpect(jsonPath("$.cloned").value(false));
    }

    @Test
    void createReturns201WhenCloningGitRepo() throws Exception {
        String gitUrl = "https://github.com/org/demo.git";
        WorkspaceResponse response = new WorkspaceResponse("demo", "/root/workspace/demo", gitUrl, true);
        when(workspaceService.create("demo", gitUrl)).thenReturn(response);

        mockMvc.perform(post("/api/v1/workspaces")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"demo\", \"gitUrl\": \"" + gitUrl + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("demo"))
                .andExpect(jsonPath("$.gitUrl").value(gitUrl))
                .andExpect(jsonPath("$.cloned").value(true));
    }

    @Test
    void createReturns400OnInvalidWorkspaceName() throws Exception {
        mockMvc.perform(post("/api/v1/workspaces")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"../evil\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));

        verifyNoInteractions(workspaceService);
    }

    @Test
    void createReturns400OnBlankWorkspaceName() throws Exception {
        mockMvc.perform(post("/api/v1/workspaces")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"  \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("INVALID_INPUT"));

        verifyNoInteractions(workspaceService);
    }

    @Test
    void createReturns409WhenWorkspaceAlreadyExists() throws Exception {
        when(workspaceService.create("existing", null))
                .thenThrow(new WorkspaceAlreadyExistsException("Workspace already exists: existing"));

        mockMvc.perform(post("/api/v1/workspaces")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"existing\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("WORKSPACE_ALREADY_EXISTS"));
    }

    @Test
    void createReturns502WhenGitCloneFails() throws Exception {
        String gitUrl = "https://github.com/org/missing.git";
        when(workspaceService.create("missing", gitUrl))
                .thenThrow(new GitCloneException("Git clone failed with exit code 128."));

        mockMvc.perform(post("/api/v1/workspaces")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\": \"missing\", \"gitUrl\": \"" + gitUrl + "\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("GIT_CLONE_FAILED"));
    }

    @Test
    void registerLocalReturnsWorkspaceSummary() throws Exception {
        WorkspaceResponse response = new WorkspaceResponse("local-my-app-abcd1234", "C:/projects/my-app", null, true);
        when(workspaceService.registerLocalDirectory("C:/projects/my-app")).thenReturn(response);

        mockMvc.perform(post("/api/v1/workspaces/register-local")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"path\": \"C:/projects/my-app\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("local-my-app-abcd1234"))
                .andExpect(jsonPath("$.path").value("C:/projects/my-app"))
                .andExpect(jsonPath("$.cloned").value(true));
    }
}
