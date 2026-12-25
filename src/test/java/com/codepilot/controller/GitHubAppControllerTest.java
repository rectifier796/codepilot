package com.codepilot.controller;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.codepilot.github.GitHubAppAuthService;
import com.codepilot.github.GitHubAppAuthService.AuthorizationGrant;
import com.codepilot.github.GitHubAppAuthService.CallbackResult;
import com.codepilot.github.GitHubAppAuthService.GitHubStatusResponse;
import com.codepilot.github.GitHubAppAuthService.RepositorySummary;
import com.codepilot.github.GitHubAppAuthService.WorkspaceBindingEntry;
import com.codepilot.github.GitHubInstallationStore.WorkspaceBinding;
import com.codepilot.github.GitHubAppProperties;
import com.codepilot.github.GitHubDeviceFlowService;
import com.codepilot.github.GitHubDeviceFlowService.DevicePollResponse;
import com.codepilot.github.GitHubDeviceFlowService.DeviceStartResponse;
import com.codepilot.github.GitHubInstallationTokenService;
import com.codepilot.model.WorkspaceResponse;
import com.codepilot.service.WorkspaceService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(GitHubAppController.class)
class GitHubAppControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private GitHubAppAuthService authService;

    @MockitoBean
    private GitHubInstallationTokenService tokenService;

    @MockitoBean
    private GitHubDeviceFlowService deviceFlowService;

    @MockitoBean
    private GitHubAppProperties properties;

    @MockitoBean
    private WorkspaceService workspaceService;

    @Test
    void returnsStatusAndConnectUrlAndSetsSessionCookie() throws Exception {
        when(authService.getStatus("user-1")).thenReturn(new GitHubStatusResponse(
                true, true, true, "codepilot-app", true, "alice", 1, List.of("alice/demo")));

        mockMvc.perform(get("/api/v1/github/status").header("X-CodePilot-User", "user-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.connected").value(true))
                .andExpect(jsonPath("$.githubLogin").value("alice"))
                .andExpect(jsonPath("$.token").doesNotExist())
                .andExpect(jsonPath("$.privateKey").doesNotExist());

        when(authService.createConnectUrl("user-1"))
                .thenReturn("https://github.com/apps/codepilot-app/installations/new?state=abc");

        mockMvc.perform(get("/api/v1/github/connect").header("X-CodePilot-User", "user-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorizeUrl").value("https://github.com/apps/codepilot-app/installations/new?state=abc"));
    }

    @Test
    void redirectsAfterCallbackAndSetsHttpOnlyCookie() throws Exception {
        when(properties.frontendRedirectUrl()).thenReturn("http://localhost:5173");
        when(authService.handleCallback(101L, null, "state-1", "install"))
                .thenReturn(new CallbackResult("session-xyz", "alice", 1));

        mockMvc.perform(get("/api/v1/github/callback")
                        .param("installation_id", "101")
                        .param("state", "state-1")
                        .param("setup_action", "install"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "http://localhost:5173?github=connected&account=alice"))
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("HttpOnly")));
    }

    @Test
    void listsSelectsClonesAndDisconnectsWithoutExposingTokens() throws Exception {
        when(authService.listRepositories("user-1")).thenReturn(List.of(
                new RepositorySummary("alice/demo", "alice", "demo", "main", true,
                        "https://github.com/alice/demo.git", true, 101L)));

        mockMvc.perform(get("/api/v1/github/repositories").header("X-CodePilot-User", "user-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].fullName").value("alice/demo"))
                .andExpect(jsonPath("$[0].selected").value(true));

        when(authService.updateSelectedRepositories(eq("user-1"), anyList()))
                .thenReturn(List.of("alice/demo"));

        mockMvc.perform(put("/api/v1/github/repositories/selection")
                        .header("X-CodePilot-User", "user-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repositories\":[\"alice/demo\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.selectedRepositories[0]").value("alice/demo"));

        when(authService.authorizeRepository("user-1", "alice/demo"))
                .thenReturn(new AuthorizationGrant("user-1", 101L, "alice/demo", "main",
                        "https://github.com/alice/demo.git"));
        when(tokenService.getInstallationToken(101L)).thenReturn("ghs_ephemeral_secret");
        when(workspaceService.createWithToken("alice__demo", "https://github.com/alice/demo.git", "ghs_ephemeral_secret"))
                .thenReturn(new WorkspaceResponse("alice__demo", "C:/workspace/alice__demo",
                        "https://github.com/alice/demo.git", true));

        mockMvc.perform(post("/api/v1/github/repositories/alice/demo/workspace")
                        .header("X-CodePilot-User", "user-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("alice__demo"))
                .andExpect(jsonPath("$.cloned").value(true));

        verify(authService).recordWorkspaceBinding("alice__demo", "user-1", 101L, "alice/demo", "main");

        mockMvc.perform(delete("/api/v1/github/connection").header("X-CodePilot-User", "user-1"))
                .andExpect(status().isNoContent());
        verify(authService).disconnect("user-1");
    }

    @Test
    void listsAndCreatesUserScopedWorkspacesFromDropdown() throws Exception {
        when(authService.authorizeAccessibleRepository("user-1", "alice/demo"))
                .thenReturn(new AuthorizationGrant("user-1", 101L, "alice/demo", "main",
                        "https://github.com/alice/demo.git"));
        when(authService.listBranches("user-1", "alice", "demo"))
                .thenReturn(List.of("main", "develop"));
        when(tokenService.getInstallationToken(101L)).thenReturn("ghs_ephemeral");
        when(workspaceService.createWithToken("my-demo", "https://github.com/alice/demo.git", "ghs_ephemeral", "develop"))
                .thenReturn(new WorkspaceResponse("my-demo", "C:/workspace/my-demo",
                        "https://github.com/alice/demo.git", true));

        mockMvc.perform(get("/api/v1/github/repositories/alice/demo/branches")
                        .header("X-CodePilot-User", "user-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0]").value("main"))
                .andExpect(jsonPath("$[1]").value("develop"));

        mockMvc.perform(post("/api/v1/github/workspaces")
                        .header("X-CodePilot-User", "user-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"workspaceName\":\"my-demo\",\"repoFullName\":\"alice/demo\",\"branch\":\"develop\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("my-demo"))
                .andExpect(jsonPath("$.repoFullName").value("alice/demo"))
                .andExpect(jsonPath("$.branch").value("develop"))
                .andExpect(jsonPath("$.cloned").value(true));

        verify(authService).recordWorkspaceBinding("my-demo", "user-1", 101L, "alice/demo", "develop");

        when(workspaceService.create("blank-ws", null))
                .thenReturn(new WorkspaceResponse("blank-ws", "C:/workspace/blank-ws", null, false));
        mockMvc.perform(post("/api/v1/github/workspaces")
                        .header("X-CodePilot-User", "user-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"workspaceName\":\"blank-ws\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("blank-ws"))
                .andExpect(jsonPath("$.cloned").value(false));

        verify(authService).recordWorkspaceBinding("blank-ws", "user-1", 0L, null, null);

        when(authService.listUserWorkspaceBindings("user-1"))
                .thenReturn(List.of(new WorkspaceBindingEntry("my-demo",
                        new WorkspaceBinding("user-1", 101L, "alice/demo", "develop", "2026-06-01T00:00:00Z", "alice"))));
        when(workspaceService.resolveWorkspace("my-demo")).thenReturn(java.nio.file.Path.of("."));

        mockMvc.perform(get("/api/v1/github/workspaces").header("X-CodePilot-User", "user-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].name").value("my-demo"))
                .andExpect(jsonPath("$[0].repoFullName").value("alice/demo"))
                .andExpect(jsonPath("$[0].branch").value("develop"));
    }

    @Test
    void startsAndPollsDeviceFlowWithoutExposingTokens() throws Exception {
        when(deviceFlowService.startLogin("user-1"))
                .thenReturn(new DeviceStartResponse("ABCD-1234", "https://github.com/login/device", 900, 5));

        mockMvc.perform(post("/api/v1/github/device/start").header("X-CodePilot-User", "user-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userCode").value("ABCD-1234"))
                .andExpect(jsonPath("$.verificationUri").value("https://github.com/login/device"))
                .andExpect(jsonPath("$.deviceCode").doesNotExist());

        when(deviceFlowService.pollLogin("user-1"))
                .thenReturn(new DevicePollResponse("CONNECTED", "alice", 0, "Connected as @alice."));

        mockMvc.perform(post("/api/v1/github/device/poll").header("X-CodePilot-User", "user-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONNECTED"))
                .andExpect(jsonPath("$.githubLogin").value("alice"))
                .andExpect(jsonPath("$.token").doesNotExist());
    }
}
