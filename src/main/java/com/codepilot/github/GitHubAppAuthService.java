package com.codepilot.github;

import com.codepilot.exception.GitHubAppException;
import com.codepilot.exception.GitHubAuthorizationException;
import com.codepilot.github.GitHubInstallationStore.InstallationRecord;
import com.codepilot.github.GitHubInstallationStore.PendingAuthState;
import com.codepilot.github.GitHubInstallationStore.UserConnection;
import com.codepilot.github.GitHubInstallationStore.WorkspaceBinding;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Manages GitHub App user authorization, installation binding, repository selection,
 * and per-user repository/workspace authorization checks.
 * Strictly separated from AI agent logic; never exposes tokens, JWTs, or private keys.
 */
@Service
public class GitHubAppAuthService {

    private static final Logger LOG = LoggerFactory.getLogger(GitHubAppAuthService.class);
    private static final Duration STATE_TTL = Duration.ofMinutes(10);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final GitHubAppProperties properties;
    private final GitHubAppJwtService jwtService;
    private final GitHubInstallationTokenService tokenService;
    private final GitHubInstallationStore store;
    private final GitHubApiClient apiClient;
    private final Clock clock;

    @Autowired
    public GitHubAppAuthService(
            GitHubAppProperties properties,
            GitHubAppJwtService jwtService,
            GitHubInstallationTokenService tokenService,
            GitHubInstallationStore store) {
        this(properties, jwtService, tokenService, store, defaultApiClient(properties.apiBaseUrl()), Clock.systemUTC());
    }

    GitHubAppAuthService(
            GitHubAppProperties properties,
            GitHubAppJwtService jwtService,
            GitHubInstallationTokenService tokenService,
            GitHubInstallationStore store,
            GitHubApiClient apiClient,
            Clock clock) {
        this.properties = properties;
        this.jwtService = jwtService;
        this.tokenService = tokenService;
        this.store = store;
        this.apiClient = apiClient;
        this.clock = clock;
    }

    public GitHubStatusResponse getStatus(String userId) {
        requireUserId(userId);
        Optional<UserConnection> connection = store.getUserConnection(userId);
        if (connection.isEmpty()) {
            return new GitHubStatusResponse(
                    properties.enabled(),
                    properties.isAppConfigured(),
                    properties.isOAuthConfigured(),
                    properties.isDeviceFlowConfigured(),
                    properties.appSlug(),
                    false,
                    null,
                    0,
                    List.of());
        }
        UserConnection conn = connection.get();
        List<String> selected = List.copyOf(store.getSelectedRepositories(userId));
        return new GitHubStatusResponse(
                properties.enabled(),
                properties.isAppConfigured(),
                properties.isOAuthConfigured(),
                properties.isDeviceFlowConfigured(),
                properties.appSlug(),
                true,
                conn.githubLogin(),
                conn.installations() != null ? conn.installations().size() : 0,
                selected);
    }

    public String createConnectUrl(String userId) {
        requireUserId(userId);
        if (!properties.isAppConfigured()) {
            throw new GitHubAppException(
                    "GitHub App is not configured. Set GITHUB_APP_ID and GITHUB_APP_PRIVATE_KEY (or GITHUB_APP_PRIVATE_KEY_PATH).");
        }
        String state = generateCsrfState();
        store.savePendingState(state, userId, clock.instant().plus(STATE_TTL));
        String encodedState = URLEncoder.encode(state, StandardCharsets.UTF_8);

        // Prefer OAuth authorize when configured so already-installed users redirect straight
        // back to CodePilot instead of landing on GitHub's installation settings page.
        if (properties.isOAuthConfigured()) {
            return "https://github.com/login/oauth/authorize?client_id="
                    + URLEncoder.encode(properties.oauthClientId(), StandardCharsets.UTF_8)
                    + "&state=" + encodedState;
        }
        if (!properties.appSlug().isBlank()) {
            return buildInstallUrl(encodedState);
        }
        throw new GitHubAppException(
                "Configure GITHUB_APP_CLIENT_ID/GITHUB_APP_CLIENT_SECRET or GITHUB_APP_SLUG to start GitHub App authorization.");
    }

    private String buildInstallUrl(String encodedState) {
        return "https://github.com/apps/"
                + URLEncoder.encode(properties.appSlug(), StandardCharsets.UTF_8)
                + "/installations/new?state=" + encodedState;
    }

    public CallbackResult handleCallback(Long installationId, String code, String state, String setupAction) {
        Instant now = clock.instant();
        PendingAuthState pending = store.consumePendingState(state, now)
                .orElseThrow(() -> new GitHubAuthorizationException(
                        "Invalid or expired GitHub authorization state. Please try connecting again."));
        String userId = pending.userId();

        String githubLogin = null;
        List<InstallationRecord> boundInstallations = new ArrayList<>();

        if (code != null && !code.isBlank() && properties.isOAuthConfigured()) {
            String userAccessToken = apiClient.exchangeOAuthCode(
                    properties.oauthClientId(), properties.oauthClientSecret(), code.trim());
            githubLogin = apiClient.fetchAuthenticatedUserLogin(userAccessToken);
            if (installationId == null || installationId <= 0) {
                boundInstallations.addAll(apiClient.fetchUserInstallations(userAccessToken));
            }
            // User access token goes out of scope immediately and is never stored.
        }

        if (installationId != null && installationId > 0) {
            String appJwt = jwtService.generateAppJwt();
            InstallationRecord record = apiClient.fetchInstallation(installationId, appJwt);
            boundInstallations.add(record);
        }

        if (boundInstallations.isEmpty()) {
            if ("request".equalsIgnoreCase(setupAction)) {
                throw new GitHubAppException(
                        "GitHub App installation is pending organization owner approval.");
            }
            // User completed OAuth login but hasn't installed the GitHub App yet — send them to install it.
            if (githubLogin != null && !properties.appSlug().isBlank()) {
                String installState = generateCsrfState();
                store.savePendingState(installState, userId, now.plus(STATE_TTL));
                String installUrl = buildInstallUrl(URLEncoder.encode(installState, StandardCharsets.UTF_8));
                return new CallbackResult(userId, githubLogin, 0, installUrl);
            }
            throw new GitHubAppException(
                    "GitHub callback did not include an accessible GitHub App installation.");
        }

        for (InstallationRecord record : boundInstallations) {
            store.bindInstallation(userId, githubLogin, record, now);
        }
        if (githubLogin != null && !githubLogin.isBlank()) {
            store.reassignWorkspacesByLogin(githubLogin, userId);
        }
        LOG.info("Bound {} GitHub App installation(s) for session user", boundInstallations.size());
        return new CallbackResult(userId, githubLogin != null ? githubLogin : boundInstallations.get(0).accountLogin(),
                boundInstallations.size(), null);
    }

    public List<RepositorySummary> listRepositories(String userId) {
        UserConnection conn = requireConnectedUser(userId);
        Set<String> selected = store.getSelectedRepositories(userId);
        Map<String, RepositorySummary> byName = new LinkedHashMap<>();

        for (InstallationRecord installation : conn.installations()) {
            String installationToken = tokenService.getInstallationToken(installation.installationId());
            List<RemoteRepository> repos = apiClient.fetchInstallationRepositories(installationToken);
            for (RemoteRepository repo : repos) {
                String key = normalizeRepoName(repo.fullName());
                byName.put(key, new RepositorySummary(
                        repo.fullName(),
                        repo.owner(),
                        repo.name(),
                        repo.defaultBranch(),
                        repo.isPrivate(),
                        repo.cloneUrl(),
                        selected.contains(key),
                        installation.installationId()));
            }
        }
        return List.copyOf(byName.values());
    }

    public List<String> listBranches(String userId, String owner, String repo) {
        AuthorizationGrant grant = authorizeAccessibleRepository(userId, owner.trim() + "/" + repo.trim());
        String installationToken = tokenService.getInstallationToken(grant.installationId());
        return apiClient.fetchBranches(installationToken, owner.trim(), repo.trim());
    }

    public List<String> updateSelectedRepositories(String userId, List<String> repoFullNames) {
        requireConnectedUser(userId);
        List<RepositorySummary> accessible = listRepositories(userId);
        Map<String, String> accessibleCanonical = new LinkedHashMap<>();
        for (RepositorySummary repo : accessible) {
            accessibleCanonical.put(normalizeRepoName(repo.fullName()), repo.fullName());
        }

        Set<String> normalized = new LinkedHashSet<>();
        List<String> canonicalResult = new ArrayList<>();
        if (repoFullNames != null) {
            for (String raw : repoFullNames) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                String key = normalizeRepoName(raw);
                String canonical = accessibleCanonical.get(key);
                if (canonical == null) {
                    throw new GitHubAuthorizationException(
                            "Repository is not accessible under your GitHub App connection: " + raw.trim());
                }
                if (normalized.add(key)) {
                    canonicalResult.add(canonical);
                }
            }
        }
        store.setSelectedRepositories(userId, normalized);
        return canonicalResult;
    }

    public AuthorizationGrant authorizeRepository(String userId, String repoFullName) {
        requireConnectedUser(userId);
        String key = normalizeRepoName(repoFullName);
        Set<String> selected = store.getSelectedRepositories(userId);
        if (!selected.contains(key)) {
            throw new GitHubAuthorizationException(
                    "Repository '" + repoFullName + "' is not authorized for CodePilot access. Select it first.");
        }
        for (RepositorySummary repo : listRepositories(userId)) {
            if (normalizeRepoName(repo.fullName()).equals(key)) {
                return new AuthorizationGrant(
                        userId, repo.installationId(), repo.fullName(), repo.defaultBranch(), repo.cloneUrl());
            }
        }
        throw new GitHubAuthorizationException(
                "Repository '" + repoFullName + "' is no longer accessible under your GitHub App installation.");
    }

    public AuthorizationGrant authorizeAccessibleRepository(String userId, String repoFullName) {
        requireConnectedUser(userId);
        String key = normalizeRepoName(repoFullName);
        for (RepositorySummary repo : listRepositories(userId)) {
            if (normalizeRepoName(repo.fullName()).equals(key)) {
                return new AuthorizationGrant(
                        userId, repo.installationId(), repo.fullName(), repo.defaultBranch(), repo.cloneUrl());
            }
        }
        throw new GitHubAuthorizationException(
                "Repository '" + repoFullName + "' is not accessible under your GitHub App installation.");
    }

    public AuthorizationGrant authorizeWorkspaceForPr(String workspaceId, String requestingUserId) {
        WorkspaceBinding binding = store.getWorkspaceBinding(workspaceId)
                .orElseThrow(() -> new GitHubAuthorizationException(
                        "Workspace is not linked to an authorized GitHub App repository."));

        if (requestingUserId != null && !requestingUserId.isBlank()
                && !requestingUserId.equals(binding.userId())) {
            throw new GitHubAuthorizationException(
                    "You are not authorized to push changes or open a Pull Request for this workspace.");
        }
        if (binding.repoFullName() == null || binding.repoFullName().isBlank()) {
            throw new GitHubAuthorizationException(
                    "Workspace is not linked to a GitHub repository.");
        }
        Set<String> selected = store.getSelectedRepositories(binding.userId());
        if (!selected.isEmpty()) {
            return authorizeRepository(binding.userId(), binding.repoFullName());
        }
        return authorizeAccessibleRepository(binding.userId(), binding.repoFullName());
    }

    public List<WorkspaceBindingEntry> listUserWorkspaceBindings(String userId) {
        requireConnectedUser(userId);
        return listWorkspaceBindingsUnchecked(userId);
    }

    public List<WorkspaceBindingEntry> listWorkspaceBindingsUnchecked(String userId) {
        requireUserId(userId);
        List<WorkspaceBindingEntry> entries = new ArrayList<>();
        store.listWorkspaceBindingsForUser(userId).forEach((name, binding) ->
                entries.add(new WorkspaceBindingEntry(name, binding)));
        return entries;
    }

    public Optional<WorkspaceBinding> getWorkspaceBinding(String workspaceId) {
        return store.getWorkspaceBinding(workspaceId);
    }

    public void recordWorkspaceBinding(
            String workspaceId, String userId, long installationId, String repoFullName, String defaultBranch) {
        String ownerLogin = store.getUserConnection(userId)
                .map(UserConnection::githubLogin)
                .orElse(null);
        recordWorkspaceBinding(workspaceId, userId, installationId, repoFullName, defaultBranch, ownerLogin);
    }

    public void recordWorkspaceBinding(
            String workspaceId,
            String userId,
            long installationId,
            String repoFullName,
            String defaultBranch,
            String ownerLogin) {
        store.saveWorkspaceBinding(
                workspaceId,
                new WorkspaceBinding(
                        userId, installationId, repoFullName, defaultBranch,
                        clock.instant().toString(), ownerLogin));
    }

    public void disconnect(String userId) {
        requireUserId(userId);
        List<Long> orphanedInstallations = store.removeUserConnection(userId);
        for (Long installationId : orphanedInstallations) {
            tokenService.evict(installationId);
        }
    }

    private UserConnection requireConnectedUser(String userId) {
        requireUserId(userId);
        return store.getUserConnection(userId)
                .orElseThrow(() -> new GitHubAuthorizationException(
                        "No GitHub App account connected. Connect your GitHub account first."));
    }

    private static void requireUserId(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new GitHubAuthorizationException("Missing user session identifier.");
        }
    }

    private static String normalizeRepoName(String repoFullName) {
        return repoFullName == null ? "" : repoFullName.trim().toLowerCase(Locale.ROOT);
    }

    private static String generateCsrfState() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static GitHubApiClient defaultApiClient(String apiBaseUrl) {
        RestClient apiRest = RestClient.builder()
                .baseUrl(apiBaseUrl)
                .defaultHeader("Accept", "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                .defaultHeader("User-Agent", "CodePilot")
                .build();

        RestClient oauthRest = RestClient.builder()
                .baseUrl("https://github.com")
                .defaultHeader("Accept", "application/json")
                .defaultHeader("User-Agent", "CodePilot")
                .build();

        return new GitHubApiClient() {
            @Override
            public String exchangeOAuthCode(String clientId, String clientSecret, String code) {
                try {
                    Map<?, ?> response = oauthRest.post()
                            .uri("/login/oauth/access_token")
                            .contentType(MediaType.APPLICATION_JSON)
                            .body(Map.of(
                                    "client_id", clientId,
                                    "client_secret", clientSecret,
                                    "code", code))
                            .retrieve()
                            .body(Map.class);
                    if (response == null || response.get("access_token") == null) {
                        throw new GitHubAppException("GitHub OAuth code exchange did not return an access token.");
                    }
                    return response.get("access_token").toString();
                } catch (RestClientException ex) {
                    throw new GitHubAppException("Failed to complete GitHub OAuth code exchange.");
                }
            }

            @Override
            public String fetchAuthenticatedUserLogin(String userAccessToken) {
                try {
                    Map<?, ?> response = apiRest.get()
                            .uri("/user")
                            .header("Authorization", "Bearer " + userAccessToken)
                            .retrieve()
                            .body(Map.class);
                    if (response == null || response.get("login") == null) {
                        throw new GitHubAppException("Failed to read GitHub user profile.");
                    }
                    return response.get("login").toString();
                } catch (RestClientException ex) {
                    throw new GitHubAppException("Failed to fetch authenticated GitHub user.");
                }
            }

            @Override
            public List<InstallationRecord> fetchUserInstallations(String userAccessToken) {
                try {
                    Map<?, ?> response = apiRest.get()
                            .uri("/user/installations")
                            .header("Authorization", "Bearer " + userAccessToken)
                            .retrieve()
                            .body(Map.class);
                    return parseInstallations(response);
                } catch (RestClientException ex) {
                    throw new GitHubAppException("Failed to list user GitHub App installations.");
                }
            }

            @Override
            public InstallationRecord fetchInstallation(long installationId, String appJwt) {
                try {
                    Map<?, ?> response = apiRest.get()
                            .uri("/app/installations/{installationId}", installationId)
                            .header("Authorization", "Bearer " + appJwt)
                            .retrieve()
                            .body(Map.class);
                    if (response == null) {
                        throw new GitHubAppException("GitHub returned empty installation details.");
                    }
                    return parseSingleInstallation(response, installationId);
                } catch (RestClientException ex) {
                    throw new GitHubAppException("Failed to verify GitHub App installation " + installationId + ".");
                }
            }

            @Override
            public List<RemoteRepository> fetchInstallationRepositories(String installationToken) {
                try {
                    Map<?, ?> response = apiRest.get()
                            .uri("/installation/repositories?per_page=100")
                            .header("Authorization", "Bearer " + installationToken)
                            .retrieve()
                            .body(Map.class);
                    return parseRepositories(response);
                } catch (RestClientException ex) {
                    throw new GitHubAppException("Failed to list repositories for GitHub App installation.");
                }
            }

            @Override
            public List<String> fetchBranches(String installationToken, String owner, String repo) {
                try {
                    List<?> list = apiRest.get()
                            .uri("/repos/{owner}/{repo}/branches?per_page=100", owner, repo)
                            .header("Authorization", "Bearer " + installationToken)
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

    @SuppressWarnings("unchecked")
    private static List<InstallationRecord> parseInstallations(Map<?, ?> response) {
        if (response == null || !(response.get("installations") instanceof List<?> list)) {
            return List.of();
        }
        List<InstallationRecord> result = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map && map.get("id") instanceof Number num) {
                result.add(parseSingleInstallation(map, num.longValue()));
            }
        }
        return result;
    }

    private static InstallationRecord parseSingleInstallation(Map<?, ?> map, long fallbackId) {
        long id = map.get("id") instanceof Number num ? num.longValue() : fallbackId;
        String login = "";
        String type = "User";
        if (map.get("account") instanceof Map<?, ?> account) {
            if (account.get("login") != null) {
                login = account.get("login").toString();
            }
            if (account.get("type") != null) {
                type = account.get("type").toString();
            }
        }
        return new InstallationRecord(id, login, type);
    }

    private static List<RemoteRepository> parseRepositories(Map<?, ?> response) {
        if (response == null || !(response.get("repositories") instanceof List<?> list)) {
            return List.of();
        }
        List<RemoteRepository> repos = new ArrayList<>();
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
                repos.add(new RemoteRepository(
                        fullName, owner, name,
                        defaultBranch.isEmpty() ? "main" : defaultBranch,
                        isPrivate,
                        cloneUrl.isEmpty() ? "https://github.com/" + fullName + ".git" : cloneUrl));
            }
        }
        return repos;
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString();
    }

    public record GitHubStatusResponse(
            boolean enabled,
            boolean appConfigured,
            boolean oauthConfigured,
            boolean deviceFlowConfigured,
            String appSlug,
            boolean connected,
            String githubLogin,
            int installationsCount,
            List<String> selectedRepositories) {
        public GitHubStatusResponse(
                boolean enabled,
                boolean appConfigured,
                boolean oauthConfigured,
                String appSlug,
                boolean connected,
                String githubLogin,
                int installationsCount,
                List<String> selectedRepositories) {
            this(enabled, appConfigured, oauthConfigured, false, appSlug,
                    connected, githubLogin, installationsCount, selectedRepositories);
        }
    }

    public record RepositorySummary(
            String fullName,
            String owner,
            String name,
            String defaultBranch,
            boolean isPrivate,
            String cloneUrl,
            boolean selected,
            long installationId) {
    }

    public record CallbackResult(String userId, String githubLogin, int installationsCount, String installRedirectUrl) {
        public CallbackResult(String userId, String githubLogin, int installationsCount) {
            this(userId, githubLogin, installationsCount, null);
        }
    }

    public record AuthorizationGrant(
            String userId,
            long installationId,
            String repoFullName,
            String defaultBranch,
            String cloneUrl) {
    }

    public record WorkspaceBindingEntry(String workspaceId, WorkspaceBinding binding) {
    }

    record RemoteRepository(
            String fullName,
            String owner,
            String name,
            String defaultBranch,
            boolean isPrivate,
            String cloneUrl) {
    }

    interface GitHubApiClient {
        String exchangeOAuthCode(String clientId, String clientSecret, String code);

        String fetchAuthenticatedUserLogin(String userAccessToken);

        List<InstallationRecord> fetchUserInstallations(String userAccessToken);

        InstallationRecord fetchInstallation(long installationId, String appJwt);

        List<RemoteRepository> fetchInstallationRepositories(String installationToken);

        default List<String> fetchBranches(String installationToken, String owner, String repo) {
            return List.of();
        }
    }
}
