package com.codepilot.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.codepilot.exception.GitHubAuthorizationException;
import com.codepilot.github.GitHubAppAuthService.RepositorySummary;
import com.codepilot.github.GitHubDeviceFlowService.DeviceCodePayload;
import com.codepilot.github.GitHubDeviceFlowService.DeviceFlowClient;
import com.codepilot.github.GitHubDeviceFlowService.TokenPollPayload;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class GitHubDeviceFlowServiceTest {

    @TempDir
    Path tempDir;

    private DeviceFlowClient client;
    private GitHubDeviceFlowService service;
    private final Instant now = Instant.parse("2026-06-01T12:00:00Z");

    @BeforeEach
    void setUp() {
        GitHubAppProperties props = new GitHubAppProperties(
                true, "", "", "", "", "", "", "Iv23li_public_client_id",
                "https://api.github.com", "", "http://localhost:5173",
                tempDir.resolve("state.json").toString());
        GitHubInstallationStore store = new GitHubInstallationStore(tempDir.resolve("state.json"), new ObjectMapper());
        client = mock(DeviceFlowClient.class);
        service = new GitHubDeviceFlowService(props, store, client, Clock.fixed(now, ZoneOffset.UTC));
    }

    @Test
    void completesDeviceLoginAndKeepsTokenInMemoryOnly() {
        when(client.requestDeviceCode("Iv23li_public_client_id", "repo"))
                .thenReturn(new DeviceCodePayload("dev-secret-code", "ABCD-1234", "https://github.com/login/device", 900, 5));

        var start = service.startLogin("session-1");
        assertThat(start.userCode()).isEqualTo("ABCD-1234");
        assertThat(start.verificationUri()).isEqualTo("https://github.com/login/device");
        assertThat(service.isConnected("session-1")).isFalse();

        // Pending while user hasn't clicked Authorize yet
        when(client.pollAccessToken("Iv23li_public_client_id", "dev-secret-code"))
                .thenReturn(new TokenPollPayload("", 0, "authorization_pending", "", 0));
        assertThat(service.pollLogin("session-1").status()).isEqualTo("PENDING");

        // Slow down updates polling interval
        when(client.pollAccessToken("Iv23li_public_client_id", "dev-secret-code"))
                .thenReturn(new TokenPollPayload("", 0, "slow_down", "", 10));
        var slowDown = service.pollLogin("session-1");
        assertThat(slowDown.status()).isEqualTo("SLOW_DOWN");
        assertThat(slowDown.interval()).isEqualTo(10);

        // Authorized -> stores token in memory only and connects user
        when(client.pollAccessToken("Iv23li_public_client_id", "dev-secret-code"))
                .thenReturn(new TokenPollPayload("ghu_mem_only_token", 28800, "", "", 0));
        when(client.fetchUserLogin("ghu_mem_only_token")).thenReturn("alice");
        var connected = service.pollLogin("session-1");
        assertThat(connected.status()).isEqualTo("CONNECTED");
        assertThat(connected.githubLogin()).isEqualTo("alice");
        assertThat(service.isConnected("session-1")).isTrue();
        assertThat(service.getUserToken("session-1")).contains("ghu_mem_only_token");

        // Disconnect clears token from memory immediately
        service.disconnect("session-1");
        assertThat(service.isConnected("session-1")).isFalse();
        assertThat(service.getUserToken("session-1")).isEmpty();
    }

    @Test
    void enforcesAccessDeniedAndRepositoryAccess() {
        when(client.requestDeviceCode("Iv23li_public_client_id", "repo"))
                .thenReturn(new DeviceCodePayload("dev-2", "WXYZ-9876", "https://github.com/login/device", 900, 5));
        service.startLogin("session-2");
        when(client.pollAccessToken("Iv23li_public_client_id", "dev-2"))
                .thenReturn(new TokenPollPayload("", 0, "access_denied", "", 0));
        assertThat(service.pollLogin("session-2").status()).isEqualTo("ERROR");
        assertThat(service.isConnected("session-2")).isFalse();

        assertThatThrownBy(() -> service.listRepositories("session-2"))
                .isInstanceOf(GitHubAuthorizationException.class);

        when(client.requestDeviceCode("Iv23li_public_client_id", "repo"))
                .thenReturn(new DeviceCodePayload("dev-3", "QWER-1111", "https://github.com/login/device", 900, 5));
        service.startLogin("session-3");
        when(client.pollAccessToken("Iv23li_public_client_id", "dev-3"))
                .thenReturn(new TokenPollPayload("ghu_3", 3600, "", "", 0));
        when(client.fetchUserLogin("ghu_3")).thenReturn("bob");
        service.pollLogin("session-3");

        when(client.fetchUserRepositories("ghu_3")).thenReturn(List.of(
                new RepositorySummary("bob/app", "bob", "app", "main", true,
                        "https://github.com/bob/app.git", true, 0L)));
        assertThat(service.requireRepositoryAccess("session-3", "bob/app").fullName()).isEqualTo("bob/app");
        assertThatThrownBy(() -> service.requireRepositoryAccess("session-3", "other/secret"))
                .isInstanceOf(GitHubAuthorizationException.class);
    }
}
