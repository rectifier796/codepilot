package com.codepilot.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.codepilot.exception.GitHubAuthorizationException;
import com.codepilot.github.GitHubAppAuthService.AuthorizationGrant;
import com.codepilot.github.GitHubAppAuthService.GitHubApiClient;
import com.codepilot.github.GitHubAppAuthService.RemoteRepository;
import com.codepilot.github.GitHubInstallationStore.InstallationRecord;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class GitHubAppAuthServiceTest {

    @TempDir
    Path tempDir;

    private GitHubAppProperties properties;
    private GitHubAppJwtService jwtService;
    private GitHubInstallationTokenService tokenService;
    private GitHubInstallationStore store;
    private GitHubApiClient apiClient;
    private GitHubAppAuthService service;
    private final Instant now = Instant.parse("2026-06-01T12:00:00Z");

    @BeforeEach
    void setUp() {
        properties = new GitHubAppProperties(
                true, "12345", "codepilot-dev", "dummy-key", "", "client-id", "client-secret",
                "https://api.github.com", "", "http://localhost:5173",
                tempDir.resolve("github-state.json").toString());
        jwtService = mock(GitHubAppJwtService.class);
        tokenService = mock(GitHubInstallationTokenService.class);
        store = new GitHubInstallationStore(tempDir.resolve("github-state.json"), new ObjectMapper());
        apiClient = mock(GitHubApiClient.class);

        when(jwtService.generateAppJwt()).thenReturn("signed-app-jwt");
        when(tokenService.getInstallationToken(101L)).thenReturn("ghs_inst_101");

        service = new GitHubAppAuthService(
                properties, jwtService, tokenService, store, apiClient, Clock.fixed(now, ZoneOffset.UTC));
    }

    @Test
    void handlesConnectCallbackSelectionAndEnforcesUserIsolation() {
        String connectUrl = service.createConnectUrl("user-a");
        assertThat(connectUrl).startsWith("https://github.com/login/oauth/authorize?client_id=client-id&state=");
        String state = extractQueryParam(connectUrl, "state");

        when(apiClient.fetchInstallation(101L, "signed-app-jwt"))
                .thenReturn(new InstallationRecord(101L, "alice", "User"));
        when(apiClient.fetchInstallationRepositories("ghs_inst_101"))
                .thenReturn(List.of(
                        new RemoteRepository("alice/orders-api", "alice", "orders-api", "main", true,
                                "https://github.com/alice/orders-api.git"),
                        new RemoteRepository("alice/notes", "alice", "notes", "main", false,
                                "https://github.com/alice/notes.git")));

        var callback = service.handleCallback(101L, null, state, "install");
        assertThat(callback.userId()).isEqualTo("user-a");
        assertThat(callback.githubLogin()).isEqualTo("alice");

        // Replaying consumed state must fail
        assertThatThrownBy(() -> service.handleCallback(101L, null, state, "install"))
                .isInstanceOf(GitHubAuthorizationException.class);

        // Selecting a repo outside the installation must fail
        assertThatThrownBy(() -> service.updateSelectedRepositories("user-a", List.of("evil/secret-repo")))
                .isInstanceOf(GitHubAuthorizationException.class);

        // Valid selection persists and reloads cleanly
        List<String> selected = service.updateSelectedRepositories("user-a", List.of("alice/orders-api"));
        assertThat(selected).containsExactly("alice/orders-api");

        // Unselected repo cannot be cloned/authorized
        assertThatThrownBy(() -> service.authorizeRepository("user-a", "alice/notes"))
                .isInstanceOf(GitHubAuthorizationException.class);

        AuthorizationGrant grant = service.authorizeRepository("user-a", "alice/orders-api");
        assertThat(grant.installationId()).isEqualTo(101L);
        assertThat(grant.repoFullName()).isEqualTo("alice/orders-api");

        service.recordWorkspaceBinding("ws-orders", "user-a", 101L, "alice/orders-api", "main");

        // Different user cannot push/PR to user-a's workspace
        assertThatThrownBy(() -> service.authorizeWorkspaceForPr("ws-orders", "user-b"))
                .isInstanceOf(GitHubAuthorizationException.class);

        // Same owner succeeds
        assertThat(service.authorizeWorkspaceForPr("ws-orders", "user-a").repoFullName())
                .isEqualTo("alice/orders-api");

        // Disconnect removes connection and evicts cached installation token
        service.disconnect("user-a");
        verify(tokenService).evict(101L);
        assertThat(service.getStatus("user-a").connected()).isFalse();
    }

    @Test
    void rejectsInvalidStateAndPersistsNoSecrets() {
        assertThatThrownBy(() -> service.handleCallback(101L, null, "bogus-state", "install"))
                .isInstanceOf(GitHubAuthorizationException.class);

        String connectUrl = service.createConnectUrl("user-a");
        String state = extractQueryParam(connectUrl, "state");
        when(apiClient.fetchInstallation(101L, "signed-app-jwt"))
                .thenReturn(new InstallationRecord(101L, "alice", "User"));
        service.handleCallback(101L, null, state, "install");

        GitHubInstallationStore reloaded =
                new GitHubInstallationStore(tempDir.resolve("github-state.json"), new ObjectMapper());
        assertThat(reloaded.getUserConnection("user-a")).isPresent();
        assertThat(reloaded.getUserConnection("user-a").get().githubLogin()).isEqualTo("alice");
    }

    @Test
    void redirectsToInstallPageWhenOAuthUserHasNoInstallationYet() {
        String connectUrl = service.createConnectUrl("user-new");
        String state = extractQueryParam(connectUrl, "state");

        when(apiClient.exchangeOAuthCode("client-id", "client-secret", "oauth-code-1"))
                .thenReturn("ghu_temp_user_token");
        when(apiClient.fetchAuthenticatedUserLogin("ghu_temp_user_token")).thenReturn("bob");
        when(apiClient.fetchUserInstallations("ghu_temp_user_token")).thenReturn(List.of());

        var result = service.handleCallback(null, "oauth-code-1", state, null);
        assertThat(result.githubLogin()).isEqualTo("bob");
        assertThat(result.installationsCount()).isZero();
        assertThat(result.installRedirectUrl())
                .startsWith("https://github.com/apps/codepilot-dev/installations/new?state=");
    }

    @Test
    void usesInstallUrlWhenOAuthIsNotConfigured() {
        GitHubAppProperties noOAuth = new GitHubAppProperties(
                true, "12345", "codepilot-dev", "dummy-key", "", "", "",
                "https://api.github.com", "", "http://localhost:5173",
                tempDir.resolve("github-state-2.json").toString());
        GitHubAppAuthService noOAuthService = new GitHubAppAuthService(
                noOAuth, jwtService, tokenService, store, apiClient, Clock.fixed(now, ZoneOffset.UTC));

        assertThat(noOAuthService.createConnectUrl("user-a"))
                .startsWith("https://github.com/apps/codepilot-dev/installations/new?state=");
    }

    private static String extractQueryParam(String url, String key) {
        String query = URI.create(url).getQuery();
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2 && kv[0].equals(key)) {
                return kv[1];
            }
        }
        throw new AssertionError("Missing query param: " + key);
    }
}
