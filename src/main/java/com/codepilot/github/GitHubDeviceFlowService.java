package com.codepilot.github;

import com.codepilot.exception.GitHubAppException;
import com.codepilot.exception.GitHubAuthorizationException;
import com.codepilot.github.GitHubAppAuthService.RepositorySummary;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Zero-secret GitHub OAuth 2.0 Device Flow (same model as {@code gh auth login} and VS Code).
 * Users who clone and run CodePilot locally never need a PAT, client secret, or private key —
 * only a public GitHub client ID with "Enable Device Flow" turned on.
 * All resulting user tokens live strictly in backend JVM memory and are evicted on disconnect.
 */
@Service
public class GitHubDeviceFlowService {

    private static final Logger LOG = LoggerFactory.getLogger(GitHubDeviceFlowService.class);
    private static final String GRANT_TYPE = "urn:ietf:params:oauth:grant-type:device_code";
    private static final String DEFAULT_SCOPE = "repo";

    private final GitHubAppProperties properties;
    private final GitHubInstallationStore store;
    private final DeviceFlowClient client;
    private final Clock clock;

    private final ConcurrentHashMap<String, PendingDeviceLogin> pendingLogins = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, UserTokenEntry> tokensByUser = new ConcurrentHashMap<>();

    @Autowired
    public GitHubDeviceFlowService(GitHubAppProperties properties, GitHubInstallationStore store) {
        this(properties, store, defaultClient(properties.apiBaseUrl()), Clock.systemUTC());
    }

    GitHubDeviceFlowService(
            GitHubAppProperties properties,
            GitHubInstallationStore store,
            DeviceFlowClient client,
            Clock clock) {
        this.properties = properties;
        this.store = store;
        this.client = client;
        this.clock = clock;
    }

    public boolean isConfigured() {
        return properties.isDeviceFlowConfigured();
    }

    public DeviceStartResponse startLogin(String userId) {
        requireUserId(userId);
        String clientId = properties.effectiveDeviceClientId();
        if (clientId.isEmpty()) {
            throw new GitHubAppException(
                    "GitHub Device Flow client ID is not configured (set GITHUB_DEVICE_CLIENT_ID).");
        }
        DeviceCodePayload payload = client.requestDeviceCode(clientId, DEFAULT_SCOPE);
        if (payload == null || payload.deviceCode() == null || payload.deviceCode().isBlank()) {
            throw new GitHubAppException("GitHub did not return a device verification code.");
        }
        int interval = Math.max(payload.interval() > 0 ? payload.interval() : 5, 1);
        int expiresIn = payload.expiresIn() > 0 ? payload.expiresIn() : 900;
        String verificationUri = (payload.verificationUri() != null && !payload.verificationUri().isBlank())
                ? payload.verificationUri() : "https://github.com/login/device";

        pendingLogins.put(userId, new PendingDeviceLogin(
                payload.deviceCode(), clock.instant().plusSeconds(expiresIn), interval));

        return new DeviceStartResponse(payload.userCode(), verificationUri, expiresIn, interval);
    }

    public DevicePollResponse pollLogin(String userId) {
        requireUserId(userId);
        if (isConnected(userId)) {
            return new DevicePollResponse("CONNECTED", tokensByUser.get(userId).githubLogin(), 0, "Connected.");
        }
        PendingDeviceLogin pending = pendingLogins.get(userId);
        if (pending == null) {
            return new DevicePollResponse("ERROR", null, 0, "No active GitHub sign-in request. Start again.");
        }
        if (pending.expiresAt().isBefore(clock.instant())) {
            pendingLogins.remove(userId);
            return new DevicePollResponse("ERROR", null, 0, "Verification code expired. Please try again.");
        }

        TokenPollPayload result = client.pollAccessToken(
                properties.effectiveDeviceClientId(), pending.deviceCode());
        if (result == null) {
            return new DevicePollResponse("PENDING", null, pending.intervalSeconds(), "Waiting for approval...");
        }
        if (result.accessToken() != null && !result.accessToken().isBlank()) {
            String login = client.fetchUserLogin(result.accessToken());
            Instant expiresAt = result.expiresIn() > 0
                    ? clock.instant().plusSeconds(result.expiresIn()) : null;
            tokensByUser.put(userId, new UserTokenEntry(result.accessToken(), login, expiresAt));
            pendingLogins.remove(userId);
            store.reassignWorkspacesByLogin(login, userId);
            LOG.info("Connected GitHub account via Device Flow (login={})", login);
            return new DevicePollResponse("CONNECTED", login, 0, "Connected as @" + login + ".");
        }

        String err = result.error() != null ? result.error() : "authorization_pending";
        return switch (err) {
            case "authorization_pending" ->
                    new DevicePollResponse("PENDING", null, pending.intervalSeconds(), "Waiting for GitHub approval...");
            case "slow_down" -> {
                int newInterval = result.interval() > 0 ? result.interval() : pending.intervalSeconds() + 5;
                pendingLogins.put(userId, new PendingDeviceLogin(pending.deviceCode(), pending.expiresAt(), newInterval));
                yield new DevicePollResponse("SLOW_DOWN", null, newInterval, "Waiting for GitHub approval...");
            }
            case "access_denied" -> {
                pendingLogins.remove(userId);
                yield new DevicePollResponse("ERROR", null, 0, "GitHub authorization was canceled.");
            }
            case "expired_token" -> {
                pendingLogins.remove(userId);
                yield new DevicePollResponse("ERROR", null, 0, "Verification code expired. Please try again.");
            }
            default -> {
                pendingLogins.remove(userId);
                String msg = result.errorDescription() != null && !result.errorDescription().isBlank()
                        ? result.errorDescription() : "GitHub authorization failed (" + err + ").";
                yield new DevicePollResponse("ERROR", null, 0, msg);
            }
        };
    }

    public boolean isConnected(String userId) {
        if (userId == null || userId.isBlank()) {
            return false;
        }
        UserTokenEntry entry = tokensByUser.get(userId);
        if (entry == null) {
            return false;
        }
        if (entry.expiresAt() != null && entry.expiresAt().isBefore(clock.instant())) {
            tokensByUser.remove(userId);
            return false;
        }
        return true;
    }

    public Optional<String> getGithubLogin(String userId) {
        if (!isConnected(userId)) {
            return Optional.empty();
        }
        return Optional.ofNullable(tokensByUser.get(userId).githubLogin());
    }

    public Optional<String> getUserToken(String userId) {
        if (!isConnected(userId)) {
            return Optional.empty();
        }
        return Optional.of(tokensByUser.get(userId).accessToken());
    }

    public List<RepositorySummary> listRepositories(String userId) {
        String token = getUserToken(userId)
                .orElseThrow(() -> new GitHubAuthorizationException(
                        "No active GitHub session. Sign in with GitHub first."));
        return client.fetchUserRepositories(token);
    }

    public List<String> listBranches(String userId, String owner, String repo) {
        String token = getUserToken(userId)
                .orElseThrow(() -> new GitHubAuthorizationException(
                        "No active GitHub session. Sign in with GitHub first."));
        return client.fetchBranches(token, owner.trim(), repo.trim());
    }

    public RepositorySummary requireRepositoryAccess(String userId, String repoFullName) {
        String normalized = repoFullName == null ? "" : repoFullName.trim().toLowerCase(Locale.ROOT);
        for (RepositorySummary repo : listRepositories(userId)) {
            if (repo.fullName().toLowerCase(Locale.ROOT).equals(normalized)) {
                return repo;
            }
        }
        throw new GitHubAuthorizationException(
                "Repository '" + repoFullName + "' is not accessible under your GitHub account.");
    }

    public void disconnect(String userId) {
        if (userId == null || userId.isBlank()) {
            return;
        }
        pendingLogins.remove(userId);
        tokensByUser.remove(userId);
    }

    private static void requireUserId(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new GitHubAuthorizationException("Missing user session identifier.");
        }
    }

    private static DeviceFlowClient defaultClient(String apiBaseUrl) {
        RestClient githubWeb = RestClient.builder()
                .baseUrl("https://github.com")
                .defaultHeader("Accept", "application/json")
                .defaultHeader("User-Agent", "CodePilot")
                .build();

        RestClient apiRest = RestClient.builder()
                .baseUrl(apiBaseUrl)
                .defaultHeader("Accept", "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                .defaultHeader("User-Agent", "CodePilot")
                .build();

        return new DeviceFlowClient() {
            @Override
            public DeviceCodePayload requestDeviceCode(String clientId, String scope) {
                try {
                    Map<?, ?> response = githubWeb.post()
                            .uri("/login/device/code")
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(Map.of("client_id", clientId, "scope", scope))
                            .retrieve()
                            .body(Map.class);
                    if (response == null) {
                        throw new GitHubAppException("Empty response from GitHub device code endpoint.");
                    }
                    if (response.get("error") != null) {
                        String desc = str(response.get("error_description"));
                        throw new GitHubAppException(desc.isEmpty()
                                ? "GitHub Device Flow error: " + response.get("error")
                                : desc);
                    }
                    return new DeviceCodePayload(
                            str(response.get("device_code")),
                            str(response.get("user_code")),
                            str(response.get("verification_uri")),
                            intVal(response.get("expires_in"), 900),
                            intVal(response.get("interval"), 5));
                } catch (RestClientException ex) {
                    throw new GitHubAppException(
                            "Failed to start GitHub Device Flow. Ensure 'Enable Device Flow' is checked on the GitHub App/OAuth App.");
                }
            }

            @Override
            public TokenPollPayload pollAccessToken(String clientId, String deviceCode) {
                try {
                    Map<?, ?> response = githubWeb.post()
                            .uri("/login/oauth/access_token")
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(Map.of(
                                    "client_id", clientId,
                                    "device_code", deviceCode,
                                    "grant_type", GRANT_TYPE))
                            .retrieve()
                            .body(Map.class);
                    if (response == null) {
                        return null;
                    }
                    return new TokenPollPayload(
                            str(response.get("access_token")),
                            intVal(response.get("expires_in"), 0),
                            str(response.get("error")),
                            str(response.get("error_description")),
                            intVal(response.get("interval"), 0));
                } catch (RestClientException ex) {
                    throw new GitHubAppException("Failed to poll GitHub authorization status.");
                }
            }

            @Override
            public String fetchUserLogin(String accessToken) {
                try {
                    Map<?, ?> response = apiRest.get()
                            .uri("/user")
                            .header("Authorization", "Bearer " + accessToken)
                            .retrieve()
                            .body(Map.class);
                    if (response == null || response.get("login") == null) {
                        throw new GitHubAppException("Failed to read authenticated GitHub user.");
                    }
                    return response.get("login").toString();
                } catch (RestClientException ex) {
                    throw new GitHubAppException("Failed to fetch GitHub user profile.");
                }
            }

            @Override
            public List<RepositorySummary> fetchUserRepositories(String accessToken) {
                // For GitHub App user tokens (ghu_), prefer repositories from the user's installations.
                // For OAuth App tokens (gho_), fall back seamlessly to /user/repos.
                try {
                    Map<?, ?> instResp = apiRest.get()
                            .uri("/user/installations")
                            .header("Authorization", "Bearer " + accessToken)
                            .retrieve()
                            .body(Map.class);
                    if (instResp != null && instResp.get("installations") instanceof List<?> list && !list.isEmpty()) {
                        List<RepositorySummary> repos = new ArrayList<>();
                        for (Object item : list) {
                            if (item instanceof Map<?, ?> inst && inst.get("id") instanceof Number num) {
                                long instId = num.longValue();
                                Map<?, ?> repoResp = apiRest.get()
                                        .uri("/user/installations/{id}/repositories?per_page=100", instId)
                                        .header("Authorization", "Bearer " + accessToken)
                                        .retrieve()
                                        .body(Map.class);
                                repos.addAll(parseRepoArray(repoResp, "repositories", instId));
                            }
                        }
                        if (!repos.isEmpty()) {
                            return repos;
                        }
                    }
                } catch (RestClientException ignored) {
                    // OAuth App tokens cannot call /user/installations; fall back to /user/repos below.
                }

                try {
                    List<?> list = apiRest.get()
                            .uri("/user/repos?affiliation=owner,collaborator,organization_member&sort=updated&per_page=100")
                            .header("Authorization", "Bearer " + accessToken)
                            .retrieve()
                            .body(List.class);
                    return parseRepoList(list, 0L);
                } catch (RestClientException ex) {
                    throw new GitHubAppException("Failed to list GitHub repositories for your account.");
                }
            }

            @Override
            public List<String> fetchBranches(String accessToken, String owner, String repo) {
                try {
                    List<?> list = apiRest.get()
                            .uri("/repos/{owner}/{repo}/branches?per_page=100", owner, repo)
                            .header("Authorization", "Bearer " + accessToken)
                            .retrieve()
                            .body(List.class);
                    if (list == null) {
                        return List.of();
                    }
                    List<String> branches = new ArrayList<>();
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> map && map.get("name") != null) {
                            branches.add(map.get("name").toString());
                        }
                    }
                    return branches;
                } catch (RestClientException ex) {
                    throw new GitHubAppException("Failed to list branches for " + owner + "/" + repo + ".");
                }
            }
        };
    }

    private static List<RepositorySummary> parseRepoArray(Map<?, ?> resp, String key, long installationId) {
        if (resp == null || !(resp.get(key) instanceof List<?> list)) {
            return List.of();
        }
        return parseRepoList(list, installationId);
    }

    private static List<RepositorySummary> parseRepoList(List<?> list, long installationId) {
        if (list == null) {
            return List.of();
        }
        List<RepositorySummary> repos = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            String fullName = str(map.get("full_name"));
            String name = str(map.get("name"));
            String owner = map.get("owner") instanceof Map<?, ?> o ? str(o.get("login")) : "";
            String defaultBranch = str(map.get("default_branch"));
            boolean isPrivate = Boolean.TRUE.equals(map.get("private"));
            String cloneUrl = str(map.get("clone_url"));
            if (!fullName.isEmpty() && !owner.isEmpty() && !name.isEmpty()) {
                repos.add(new RepositorySummary(
                        fullName, owner, name,
                        defaultBranch.isEmpty() ? "main" : defaultBranch,
                        isPrivate,
                        cloneUrl.isEmpty() ? "https://github.com/" + fullName + ".git" : cloneUrl,
                        true,
                        installationId));
            }
        }
        return repos;
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString();
    }

    private static int intVal(Object value, int fallback) {
        return value instanceof Number n ? n.intValue() : fallback;
    }

    public record DeviceStartResponse(String userCode, String verificationUri, int expiresIn, int interval) {
    }

    public record DevicePollResponse(String status, String githubLogin, int interval, String message) {
    }

    record PendingDeviceLogin(String deviceCode, Instant expiresAt, int intervalSeconds) {
    }

    record UserTokenEntry(String accessToken, String githubLogin, Instant expiresAt) {
    }

    record DeviceCodePayload(
            String deviceCode, String userCode, String verificationUri, int expiresIn, int interval) {
    }

    record TokenPollPayload(
            String accessToken, int expiresIn, String error, String errorDescription, int interval) {
    }

    interface DeviceFlowClient {
        DeviceCodePayload requestDeviceCode(String clientId, String scope);

        TokenPollPayload pollAccessToken(String clientId, String deviceCode);

        String fetchUserLogin(String accessToken);

        List<RepositorySummary> fetchUserRepositories(String accessToken);

        default List<String> fetchBranches(String accessToken, String owner, String repo) {
            return List.of();
        }
    }
}
