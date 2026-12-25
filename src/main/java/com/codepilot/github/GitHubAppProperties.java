package com.codepilot.github;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Configuration properties for GitHub App authentication and repository automation.
 * All secrets (private key, client secret, webhook secret) must be supplied via environment
 * variables or gitignored {@code application-local.properties}.
 */
@ConfigurationProperties(prefix = "codepilot.github")
public record GitHubAppProperties(
        boolean enabled,
        String appId,
        String appSlug,
        String privateKey,
        String privateKeyPath,
        String oauthClientId,
        String oauthClientSecret,
        String deviceClientId,
        String apiBaseUrl,
        String baseBranch,
        String frontendRedirectUrl,
        String stateFilePath
) {
    public GitHubAppProperties(
            boolean enabled,
            String appId,
            String appSlug,
            String privateKey,
            String privateKeyPath,
            String oauthClientId,
            String oauthClientSecret,
            String apiBaseUrl,
            String baseBranch,
            String frontendRedirectUrl,
            String stateFilePath) {
        this(enabled, appId, appSlug, privateKey, privateKeyPath, oauthClientId, oauthClientSecret,
                "", apiBaseUrl, baseBranch, frontendRedirectUrl, stateFilePath);
    }

    @ConstructorBinding
    public GitHubAppProperties {
        appId = normalize(appId);
        appSlug = normalize(appSlug);
        privateKey = privateKey != null ? privateKey.trim() : "";
        privateKeyPath = normalize(privateKeyPath);
        oauthClientId = normalize(oauthClientId);
        oauthClientSecret = normalize(oauthClientSecret);
        deviceClientId = normalize(deviceClientId);
        apiBaseUrl = (apiBaseUrl == null || apiBaseUrl.isBlank())
                ? "https://api.github.com" : apiBaseUrl.trim().replaceAll("/+$", "");
        baseBranch = normalize(baseBranch);
        frontendRedirectUrl = (frontendRedirectUrl == null || frontendRedirectUrl.isBlank())
                ? "http://localhost:5173" : frontendRedirectUrl.trim().replaceAll("/+$", "");
        stateFilePath = (stateFilePath == null || stateFilePath.isBlank())
                ? "data/github-app-state.json" : stateFilePath.trim();
    }

    public boolean isAppConfigured() {
        return !appId.isEmpty() && (!privateKey.isEmpty() || !privateKeyPath.isEmpty());
    }

    public boolean isOAuthConfigured() {
        return !oauthClientId.isEmpty() && !oauthClientSecret.isEmpty();
    }

    public String effectiveDeviceClientId() {
        if (!deviceClientId.isEmpty()) {
            return deviceClientId;
        }
        return oauthClientId;
    }

    public boolean isDeviceFlowConfigured() {
        return !effectiveDeviceClientId().isEmpty();
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }
}
