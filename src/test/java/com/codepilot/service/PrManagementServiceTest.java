package com.codepilot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.codepilot.exception.GitHubAuthorizationException;
import com.codepilot.github.GitHubAppAuthService;
import com.codepilot.github.GitHubAppAuthService.AuthorizationGrant;
import com.codepilot.github.GitHubAppProperties;
import com.codepilot.github.GitHubDeviceFlowService;
import com.codepilot.github.GitHubInstallationStore.WorkspaceBinding;
import com.codepilot.github.GitHubInstallationTokenService;
import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.ArchitectResponse.ComponentDesign;
import com.codepilot.model.ArchitectStatus;
import com.codepilot.model.DeveloperResponse;
import com.codepilot.model.DeveloperResponse.VerificationReport;
import com.codepilot.model.DeveloperStatus;
import com.codepilot.model.PmResponse;
import com.codepilot.model.PmResponse.FunctionalRequirement;
import com.codepilot.model.PmStatus;
import com.codepilot.model.PrResult;
import com.codepilot.model.RequirementPriority;
import com.codepilot.model.TesterResponse;
import com.codepilot.model.TesterResponse.TestCaseSpec;
import com.codepilot.model.TesterStatus;
import com.codepilot.service.PrManagementService.GitCommandResult;
import com.codepilot.service.PrManagementService.GitHubPrResponse;
import com.codepilot.service.PrManagementService.PrDraft;
import com.codepilot.service.PrManagementService.RepoSlug;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;

class PrManagementServiceTest {

    @TempDir
    Path tempRepoDir;

    private WorkspaceService workspaceService;
    private ChatClient chatClient;
    private ChatClient.ChatClientRequestSpec requestSpec;
    private ChatClient.CallResponseSpec callResponseSpec;
    private GitHubAppProperties configuredProps;
    private GitHubAppAuthService authService;
    private GitHubInstallationTokenService tokenService;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(tempRepoDir.resolve(".git"));
        workspaceService = mock(WorkspaceService.class);
        chatClient = mock(ChatClient.class);
        requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        callResponseSpec = mock(ChatClient.CallResponseSpec.class);
        authService = mock(GitHubAppAuthService.class);
        tokenService = mock(GitHubInstallationTokenService.class);

        configuredProps = new GitHubAppProperties(
                true, "12345", "codepilot-app", "dummy-key", "", "cid", "csecret",
                "https://api.github.com", "main", "http://localhost:5173", "data/state.json");

        when(workspaceService.resolveWorkspace("demo-repo")).thenReturn(tempRepoDir);
        when(authService.getWorkspaceBinding("demo-repo"))
                .thenReturn(Optional.of(new WorkspaceBinding("user-a", 101L, "acme/demo-repo", "main", "2026-06-01T00:00:00Z")));
        when(authService.authorizeWorkspaceForPr("demo-repo", null))
                .thenReturn(new AuthorizationGrant("user-a", 101L, "acme/demo-repo", "main",
                        "https://github.com/acme/demo-repo.git"));
        when(tokenService.getInstallationToken(101L)).thenReturn("ghs_short_lived_token");
    }

    @Test
    void blocksPrCreationWhenTestingFailedOrMissing() {
        List<List<String>> gitCalls = new ArrayList<>();
        PrManagementService service = new PrManagementService(
                workspaceService, chatClient, configuredProps, authService, tokenService,
                (dir, cmd) -> {
                    gitCalls.add(cmd);
                    return new GitCommandResult(0, "");
                },
                (o, r, t, b, h, base, tok) -> {
                    throw new AssertionError("GitHub PR API must never be called when testing failed");
                });

        PrResult nullTester = service.createPullRequest("demo-repo", readyPm(), readyArch(), readyDev(), null);
        assertThat(nullTester.created()).isFalse();
        assertThat(nullTester.status()).isEqualTo("SKIPPED");

        PrResult failedTester = service.createPullRequest("demo-repo", readyPm(), readyArch(), readyDev(), failedTester());
        assertThat(failedTester.created()).isFalse();
        assertThat(failedTester.message()).contains("FAILED");

        PrResult failingReport = service.createPullRequest("demo-repo", readyPm(), readyArch(), readyDev(),
                passedTesterWithReport(new VerificationReport(
                        true, true, 0, List.of(),
                        true, false, 3, 2, 1, 0, 0, List.of("boom"),
                        false, false, List.of(), List.of("run_tests"))));
        assertThat(failingReport.created()).isFalse();
        assertThat(failingReport.message()).contains("did not pass");

        assertThat(gitCalls).isEmpty();
        verifyNoInteractions(workspaceService, chatClient, tokenService);
    }

    @Test
    void skipsWhenAppNotConfiguredOrWorkspaceNotLinkedOrNoChanges() {
        GitHubAppProperties unconfigured = new GitHubAppProperties(
                true, "", "", "", "", "", "",
                "https://api.github.com", "main", "http://localhost:5173", "data/state.json");
        PrManagementService noApp = new PrManagementService(
                workspaceService, chatClient, unconfigured, authService, tokenService,
                (dir, cmd) -> { throw new AssertionError("Should not run git"); },
                (o, r, t, b, h, base, tok) -> { throw new AssertionError("Should not call GitHub"); });
        assertThat(noApp.createPullRequest("demo-repo", readyPm(), readyArch(), readyDev(), passedTester()).status())
                .isEqualTo("SKIPPED");

        when(authService.getWorkspaceBinding("unlinked-ws")).thenReturn(Optional.empty());
        PrManagementService cleanRepo = new PrManagementService(
                workspaceService, chatClient, configuredProps, authService, tokenService,
                (dir, cmd) -> {
                    if (cmd.contains("get-url")) {
                        return new GitCommandResult(0, "https://github.com/acme/demo-repo.git");
                    }
                    if (cmd.contains("--porcelain")) {
                        return new GitCommandResult(0, "");
                    }
                    return new GitCommandResult(0, "");
                },
                (o, r, t, b, h, base, tok) -> { throw new AssertionError("Should not open PR"); });
        assertThat(cleanRepo.createPullRequest("unlinked-ws", readyPm(), readyArch(), readyDev(), passedTester()).status())
                .isEqualTo("SKIPPED");
        assertThat(cleanRepo.createPullRequest("demo-repo", readyPm(), readyArch(), readyDev(), passedTester()).status())
                .isEqualTo("SKIPPED");
    }

    @Test
    void blocksUnauthorizedUserAndMismatchedOriginRemote() {
        when(authService.authorizeWorkspaceForPr("demo-repo", "user-b"))
                .thenThrow(new GitHubAuthorizationException("Not authorized"));

        PrManagementService service = new PrManagementService(
                workspaceService, chatClient, configuredProps, authService, tokenService,
                (dir, cmd) -> new GitCommandResult(0, "https://github.com/other/hijack.git"),
                (o, r, t, b, h, base, tok) -> { throw new AssertionError("Should not call GitHub"); });

        PrResult denied = service.createPullRequest("demo-repo", "user-b", readyPm(), readyArch(), readyDev(), passedTester());
        assertThat(denied.created()).isFalse();
        assertThat(denied.status()).isEqualTo("FAILED");
        assertThat(denied.message()).contains("Not authorized");

        PrResult mismatched = service.createPullRequest("demo-repo", readyPm(), readyArch(), readyDev(), passedTester());
        assertThat(mismatched.created()).isFalse();
        assertThat(mismatched.status()).isEqualTo("FAILED");
        assertThat(mismatched.message()).contains("does not match authorized GitHub App repository");
    }

    @Test
    @SuppressWarnings("unchecked")
    void createsFeatureBranchCommitsPushesWithInstallationTokenAndOpensPr() {
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(any(String.class))).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(PrDraft.class))
                .thenReturn(new PrDraft("Add multiply endpoint", "## Summary\nAdds multiply.\n## Changes\nUpdated controller.\n## Testing\n4/4 passed."));

        List<List<String>> commands = new ArrayList<>();
        AtomicReference<String> capturedHead = new AtomicReference<>();
        AtomicReference<String> capturedBase = new AtomicReference<>();

        PrManagementService service = new PrManagementService(
                workspaceService, chatClient, configuredProps, authService, tokenService,
                (dir, cmd) -> {
                    commands.add(cmd);
                    if (cmd.contains("get-url")) {
                        return new GitCommandResult(0, "https://github.com/acme/demo-repo.git");
                    }
                    if (cmd.contains("--porcelain")) {
                        return new GitCommandResult(0, "M src/main/java/AddService.java");
                    }
                    if (cmd.contains("rev-parse") && cmd.contains("HEAD")) {
                        return new GitCommandResult(0, "abc123def456");
                    }
                    return new GitCommandResult(0, "ok");
                },
                (owner, repo, title, body, head, base, token) -> {
                    capturedHead.set(head);
                    capturedBase.set(base);
                    assertThat(owner).isEqualTo("acme");
                    assertThat(repo).isEqualTo("demo-repo");
                    assertThat(token).isEqualTo("ghs_short_lived_token");
                    return new GitHubPrResponse(42, "https://github.com/acme/demo-repo/pull/42");
                });

        PrResult result = service.createPullRequest("demo-repo", readyPm(), readyArch(), readyDev(), passedTester());

        assertThat(result.created()).isTrue();
        assertThat(result.status()).isEqualTo("CREATED");
        assertThat(result.prNumber()).isEqualTo(42);
        assertThat(result.prUrl()).isEqualTo("https://github.com/acme/demo-repo/pull/42");
        assertThat(result.baseBranch()).isEqualTo("main");
        assertThat(result.branchName()).startsWith("codepilot/multiply-endpoint-").isNotIn("main", "master");
        assertThat(capturedHead.get()).isEqualTo(result.branchName());
        assertThat(capturedBase.get()).isEqualTo("main");

        assertThat(commands).anyMatch(c -> c.contains("checkout") && c.contains("-b") && c.contains(result.branchName()));
        assertThat(commands).anyMatch(c -> c.contains("push") && c.contains(result.branchName()));
        assertThat(commands).noneMatch(c -> c.contains("push") && (c.contains("main") || c.contains("master")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void fallsBackToDeterministicDraftAndRedactsInstallationTokenOnPushFailure() {
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(any(String.class))).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(PrDraft.class)).thenThrow(new RuntimeException("LLM hiccup"));

        PrManagementService service = new PrManagementService(
                workspaceService, chatClient, configuredProps, authService, tokenService,
                (dir, cmd) -> {
                    if (cmd.contains("get-url")) {
                        return new GitCommandResult(0, "git@github.com:acme/demo-repo.git");
                    }
                    if (cmd.contains("--porcelain")) {
                        return new GitCommandResult(0, "M App.java");
                    }
                    if (cmd.contains("push")) {
                        return new GitCommandResult(128, "fatal: auth failed for ghs_short_lived_token");
                    }
                    return new GitCommandResult(0, "abc123");
                },
                (o, r, t, b, h, base, tok) -> {
                    throw new AssertionError("Should not create PR when push fails");
                });

        PrResult result = service.createPullRequest("demo-repo", readyPm(), readyArch(), readyDev(), passedTester());
        assertThat(result.created()).isFalse();
        assertThat(result.status()).isEqualTo("FAILED");
        assertThat(result.message()).doesNotContain("ghs_short_lived_token").contains("***");
    }

    @Test
    void parsesGitHubHttpsAndSshRemotes() {
        assertThat(PrManagementService.parseGitHubRepo("https://github.com/acme/repo.git"))
                .isEqualTo(new RepoSlug("acme", "repo"));
        assertThat(PrManagementService.parseGitHubRepo("https://github.com/acme/repo"))
                .isEqualTo(new RepoSlug("acme", "repo"));
        assertThat(PrManagementService.parseGitHubRepo("git@github.com:acme/repo.git"))
                .isEqualTo(new RepoSlug("acme", "repo"));
        assertThat(PrManagementService.parseGitHubRepo("https://gitlab.com/acme/repo.git")).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void createsPrUsingInMemoryDeviceFlowTokenWithoutAppPrivateKey() {
        GitHubAppProperties deviceOnlyProps = new GitHubAppProperties(
                true, "", "", "", "", "", "", "Iv23li_public",
                "https://api.github.com", "main", "http://localhost:5173", "data/state.json");
        GitHubDeviceFlowService deviceFlowService = mock(GitHubDeviceFlowService.class);
        when(authService.getWorkspaceBinding("device-ws"))
                .thenReturn(Optional.of(new WorkspaceBinding("user-d", 0L, "acme/device-repo", "main",
                        "2026-06-01T00:00:00Z", "alice")));
        when(deviceFlowService.getUserToken("user-d")).thenReturn(Optional.of("ghu_device_tok"));

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(any(String.class))).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(PrDraft.class))
                .thenReturn(new PrDraft("feat: device flow PR", "## Summary\nDone."));

        PrManagementService service = new PrManagementService(
                workspaceService, chatClient, deviceOnlyProps, authService, tokenService, deviceFlowService,
                (dir, cmd) -> {
                    if (cmd.contains("get-url")) {
                        return new GitCommandResult(0, "https://github.com/acme/device-repo.git");
                    }
                    if (cmd.contains("--porcelain")) {
                        return new GitCommandResult(0, "M App.java");
                    }
                    if (cmd.contains("rev-parse") && cmd.contains("HEAD")) {
                        return new GitCommandResult(0, "deadbeef");
                    }
                    return new GitCommandResult(0, "ok");
                },
                (owner, repo, title, body, head, base, token) -> {
                    assertThat(token).isEqualTo("ghu_device_tok");
                    return new GitHubPrResponse(7, "https://github.com/acme/device-repo/pull/7");
                });
        when(workspaceService.resolveWorkspace("device-ws")).thenReturn(tempRepoDir);

        PrResult result = service.createPullRequest("device-ws", readyPm(), readyArch(), readyDev(), passedTester());
        assertThat(result.created()).isTrue();
        assertThat(result.prNumber()).isEqualTo(7);
        assertThat(result.branchName()).startsWith("codepilot/");
    }

    @Test
    @SuppressWarnings("unchecked")
    void usesActiveDeviceFlowTokenEvenForLegacyGitHubAppWorkspaceBinding() {
        GitHubAppProperties deviceOnlyProps = new GitHubAppProperties(
                true, "", "", "", "", "", "", "Ov23li_public",
                "https://api.github.com", "main", "http://localhost:5173", "data/state.json");
        GitHubDeviceFlowService deviceFlowService = mock(GitHubDeviceFlowService.class);
        // Workspace originally cloned with a non-zero GitHub App installationId
        when(authService.getWorkspaceBinding("legacy-ws"))
                .thenReturn(Optional.of(new WorkspaceBinding("user-d", 197432233L, "acme/legacy-repo", "main",
                        "2026-06-01T00:00:00Z", "alice")));
        when(deviceFlowService.getUserToken("user-d")).thenReturn(Optional.of("gho_active_device_tok"));

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(any(String.class))).thenReturn(requestSpec);
        when(requestSpec.user(any(Consumer.class))).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callResponseSpec);
        when(callResponseSpec.entity(PrDraft.class))
                .thenReturn(new PrDraft("feat: legacy workspace PR", "## Summary\nDone."));

        PrManagementService service = new PrManagementService(
                workspaceService, chatClient, deviceOnlyProps, authService, tokenService, deviceFlowService,
                (dir, cmd) -> {
                    if (cmd.contains("get-url")) {
                        return new GitCommandResult(0, "https://github.com/acme/legacy-repo.git");
                    }
                    if (cmd.contains("--porcelain")) {
                        return new GitCommandResult(0, "M App.java");
                    }
                    if (cmd.contains("rev-parse") && cmd.contains("HEAD")) {
                        return new GitCommandResult(0, "cafebabe");
                    }
                    return new GitCommandResult(0, "ok");
                },
                (owner, repo, title, body, head, base, token) -> {
                    assertThat(token).isEqualTo("gho_active_device_tok");
                    return new GitHubPrResponse(9, "https://github.com/acme/legacy-repo/pull/9");
                });
        when(workspaceService.resolveWorkspace("legacy-ws")).thenReturn(tempRepoDir);

        PrResult result = service.createPullRequest("legacy-ws", readyPm(), readyArch(), readyDev(), passedTester());
        assertThat(result.created()).isTrue();
        assertThat(result.prNumber()).isEqualTo(9);
    }

    private static PmResponse readyPm() {
        return new PmResponse(
                PmStatus.READY, "Multiply Endpoint", "Adds multiply operation.",
                List.of("Arithmetic"),
                List.of(new FunctionalRequirement("FR-1", "Multiply numbers", RequirementPriority.MUST_HAVE)),
                List.of("Fast"), List.of("FR-1: 2 * 3 returns 6"),
                List.of(), List.of(), List.of(), List.of());
    }

    private static ArchitectResponse readyArch() {
        return new ArchitectResponse(
                ArchitectStatus.READY, "Multiply Endpoint", "Stateless service.",
                List.of("Java 21"),
                List.of(new ComponentDesign("CalcService", "SERVICE", "Multiplies values", List.of())),
                List.of(), List.of(), List.of(),
                List.of("Add multiply"), List.of("Test multiply"), List.of());
    }

    private static DeveloperResponse readyDev() {
        return new DeveloperResponse(
                DeveloperStatus.COMPLETED, "Multiply Endpoint", "Implemented multiply.",
                "C:/workspace/demo-repo", List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), null);
    }

    private static TesterResponse passedTester() {
        return passedTesterWithReport(new VerificationReport(
                true, true, 0, List.of(),
                true, true, 4, 4, 0, 0, 0, List.of(),
                false, false, List.of(), List.of("run_tests")));
    }

    private static TesterResponse passedTesterWithReport(VerificationReport report) {
        return new TesterResponse(
                TesterStatus.PASSED, "Multiply Endpoint", "All tests passed.",
                "C:/workspace/demo-repo",
                List.of(new TestCaseSpec("TC-1", "FR-1", "Multiply", "UNIT", "Exact product")),
                List.of(), List.of(), List.of(), List.of(), List.of(), report);
    }

    private static TesterResponse failedTester() {
        return new TesterResponse(
                TesterStatus.FAILED, "Multiply Endpoint", "One test failed.",
                "C:/workspace/demo-repo",
                List.of(new TestCaseSpec("TC-1", "FR-1", "Multiply", "UNIT", "Exact product")),
                List.of(), List.of(), List.of(), List.of(), List.of(), null);
    }
}
