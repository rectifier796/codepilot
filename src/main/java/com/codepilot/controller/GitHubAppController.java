package com.codepilot.controller;

import com.codepilot.exception.GitHubAppException;
import com.codepilot.exception.GitHubAuthorizationException;
import com.codepilot.github.GitHubAppAuthService;
import com.codepilot.github.GitHubAppAuthService.AuthorizationGrant;
import com.codepilot.github.GitHubAppAuthService.GitHubStatusResponse;
import com.codepilot.github.GitHubAppAuthService.RepositorySummary;
import com.codepilot.github.GitHubAppAuthService.WorkspaceBindingEntry;
import com.codepilot.github.GitHubAppProperties;
import com.codepilot.github.GitHubDeviceFlowService;
import com.codepilot.github.GitHubDeviceFlowService.DevicePollResponse;
import com.codepilot.github.GitHubDeviceFlowService.DeviceStartResponse;
import com.codepilot.github.GitHubInstallationTokenService;
import com.codepilot.model.WorkspaceResponse;
import com.codepilot.service.WorkspaceService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes GitHub App authorization, repository selection, and isolated repository-to-workspace
 * cloning endpoints. Never returns JWTs, private keys, client secrets, or installation tokens.
 */
@RestController
@RequestMapping("/api/v1/github")
public class GitHubAppController {

    static final String SESSION_COOKIE = "cp_session";
    static final String USER_HEADER = "X-CodePilot-User";
    private static final Duration SESSION_MAX_AGE = Duration.ofDays(30);

    private final GitHubAppAuthService authService;
    private final GitHubInstallationTokenService tokenService;
    private final GitHubDeviceFlowService deviceFlowService;
    private final GitHubAppProperties properties;
    private final WorkspaceService workspaceService;

    public GitHubAppController(
            GitHubAppAuthService authService,
            GitHubInstallationTokenService tokenService,
            GitHubDeviceFlowService deviceFlowService,
            GitHubAppProperties properties,
            WorkspaceService workspaceService) {
        this.authService = authService;
        this.tokenService = tokenService;
        this.deviceFlowService = deviceFlowService;
        this.properties = properties;
        this.workspaceService = workspaceService;
    }

    @GetMapping("/status")
    public GitHubStatusResponse status(HttpServletRequest request, HttpServletResponse response) {
        String userId = resolveOrCreateUserId(request, response);
        if (deviceFlowService.isConnected(userId)) {
            return new GitHubStatusResponse(
                    properties.enabled(),
                    properties.isAppConfigured(),
                    properties.isOAuthConfigured(),
                    deviceFlowService.isConfigured(),
                    properties.appSlug(),
                    true,
                    deviceFlowService.getGithubLogin(userId).orElse(null),
                    1,
                    List.of());
        }
        return authService.getStatus(userId);
    }

    @PostMapping("/device/start")
    public DeviceStartResponse startDeviceLogin(HttpServletRequest request, HttpServletResponse response) {
        String userId = resolveOrCreateUserId(request, response);
        return deviceFlowService.startLogin(userId);
    }

    @PostMapping("/device/poll")
    public DevicePollResponse pollDeviceLogin(HttpServletRequest request, HttpServletResponse response) {
        String userId = resolveOrCreateUserId(request, response);
        return deviceFlowService.pollLogin(userId);
    }

    @GetMapping("/connect")
    public Map<String, String> connect(HttpServletRequest request, HttpServletResponse response) {
        String userId = resolveOrCreateUserId(request, response);
        String authorizeUrl = authService.createConnectUrl(userId);
        return Map.of("authorizeUrl", authorizeUrl);
    }

    @GetMapping("/callback")
    public ResponseEntity<Void> callback(
            @RequestParam(name = "installation_id", required = false) Long installationId,
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "state", required = false) String state,
            @RequestParam(name = "setup_action", required = false) String setupAction) {
        String baseRedirect = properties.frontendRedirectUrl();
        try {
            var result = authService.handleCallback(installationId, code, state, setupAction);
            ResponseCookie cookie = buildSessionCookie(result.userId());
            if (result.installRedirectUrl() != null && !result.installRedirectUrl().isBlank()) {
                return ResponseEntity.status(HttpStatus.FOUND)
                        .header(HttpHeaders.SET_COOKIE, cookie.toString())
                        .location(URI.create(result.installRedirectUrl()))
                        .build();
            }
            String redirect = baseRedirect + "?github=connected&account="
                    + URLEncoder.encode(result.githubLogin() != null ? result.githubLogin() : "", StandardCharsets.UTF_8);
            return ResponseEntity.status(HttpStatus.FOUND)
                    .header(HttpHeaders.SET_COOKIE, cookie.toString())
                    .location(URI.create(redirect))
                    .build();
        } catch (GitHubAuthorizationException | GitHubAppException ex) {
            String message = ex.getMessage() != null ? ex.getMessage() : "GitHub App authorization failed.";
            String redirect = baseRedirect + "?github=error&message="
                    + URLEncoder.encode(message, StandardCharsets.UTF_8);
            return ResponseEntity.status(HttpStatus.FOUND)
                    .location(URI.create(redirect))
                    .build();
        }
    }

    @GetMapping("/repositories")
    public List<RepositorySummary> listRepositories(HttpServletRequest request, HttpServletResponse response) {
        String userId = resolveOrCreateUserId(request, response);
        if (deviceFlowService.isConnected(userId)) {
            return deviceFlowService.listRepositories(userId);
        }
        return authService.listRepositories(userId);
    }

    @GetMapping("/repositories/{owner}/{repo}/branches")
    public List<String> listBranches(
            @PathVariable String owner,
            @PathVariable String repo,
            HttpServletRequest request,
            HttpServletResponse response) {
        String userId = resolveOrCreateUserId(request, response);
        if (deviceFlowService.isConnected(userId)) {
            return deviceFlowService.listBranches(userId, owner, repo);
        }
        return authService.listBranches(userId, owner, repo);
    }

    @PutMapping("/repositories/selection")
    public Map<String, List<String>> updateSelection(
            @RequestBody RepositorySelectionRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {
        String userId = resolveOrCreateUserId(request, response);
        List<String> selected = authService.updateSelectedRepositories(
                userId, body != null ? body.repositories() : List.of());
        return Map.of("selectedRepositories", selected);
    }

    @GetMapping("/workspaces")
    public List<UserWorkspaceSummary> listUserWorkspaces(
            HttpServletRequest request, HttpServletResponse response) {
        String userId = resolveOrCreateUserId(request, response);
        List<WorkspaceBindingEntry> bindings = deviceFlowService.isConnected(userId)
                ? authService.listWorkspaceBindingsUnchecked(userId)
                : authService.listUserWorkspaceBindings(userId);
        List<UserWorkspaceSummary> result = new ArrayList<>();
        for (WorkspaceBindingEntry entry : bindings) {
            try {
                Path dir = workspaceService.resolveWorkspace(entry.workspaceId());
                boolean cloned = Files.exists(dir.resolve(".git"));
                result.add(new UserWorkspaceSummary(
                        entry.workspaceId(),
                        dir.toString(),
                        entry.binding().repoFullName(),
                        entry.binding().defaultBranch(),
                        cloned));
            } catch (RuntimeException ignored) {
                // Skip workspaces whose directory was manually deleted from disk.
            }
        }
        result.sort(Comparator.comparing(w -> w.name().toLowerCase(Locale.ROOT)));
        return result;
    }

    @PostMapping("/workspaces")
    public ResponseEntity<UserWorkspaceSummary> createUserWorkspace(
            @RequestBody CreateUserWorkspaceRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {
        String userId = resolveOrCreateUserId(request, response);
        if (body == null || body.workspaceName() == null || body.workspaceName().isBlank()) {
            throw new IllegalArgumentException("Workspace name is required.");
        }
        String workspaceName = body.workspaceName().trim();
        String repoFullName = body.repoFullName() != null ? body.repoFullName().trim() : "";
        String requestedBranch = body.branch() != null && !body.branch().isBlank() ? body.branch().trim() : null;

        if (deviceFlowService.isConnected(userId)) {
            String ownerLogin = deviceFlowService.getGithubLogin(userId).orElse(null);
            if (repoFullName.isEmpty()) {
                WorkspaceResponse created = workspaceService.create(workspaceName, null);
                authService.recordWorkspaceBinding(created.name(), userId, 0L, null, null, ownerLogin);
                return ResponseEntity.status(HttpStatus.CREATED)
                        .body(new UserWorkspaceSummary(created.name(), created.path(), null, null, false));
            }
            RepositorySummary repo = deviceFlowService.requireRepositoryAccess(userId, repoFullName);
            String targetBranch = requestedBranch != null ? requestedBranch : repo.defaultBranch();
            String token = deviceFlowService.getUserToken(userId)
                    .orElseThrow(() -> new GitHubAuthorizationException("No active GitHub session."));
            WorkspaceResponse created = workspaceService.createWithToken(
                    workspaceName, repo.cloneUrl(), token, targetBranch);
            authService.recordWorkspaceBinding(
                    created.name(), userId, 0L, repo.fullName(), targetBranch, ownerLogin);
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(new UserWorkspaceSummary(created.name(), created.path(), repo.fullName(), targetBranch, true));
        }

        if (repoFullName.isEmpty()) {
            WorkspaceResponse created = workspaceService.create(workspaceName, null);
            authService.recordWorkspaceBinding(created.name(), userId, 0L, null, null);
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(new UserWorkspaceSummary(created.name(), created.path(), null, null, false));
        }

        AuthorizationGrant grant = authService.authorizeAccessibleRepository(userId, repoFullName);
        String targetBranch = requestedBranch != null ? requestedBranch : grant.defaultBranch();
        String installationToken = tokenService.getInstallationToken(grant.installationId());
        WorkspaceResponse created = workspaceService.createWithToken(
                workspaceName, grant.cloneUrl(), installationToken, targetBranch);
        authService.recordWorkspaceBinding(
                created.name(), userId, grant.installationId(), grant.repoFullName(), targetBranch);

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(new UserWorkspaceSummary(created.name(), created.path(), grant.repoFullName(), targetBranch, true));
    }

    @PostMapping("/repositories/{owner}/{repo}/workspace")
    public ResponseEntity<WorkspaceResponse> cloneIntoWorkspace(
            @PathVariable String owner,
            @PathVariable String repo,
            @RequestBody(required = false) CloneWorkspaceRequest body,
            HttpServletRequest request,
            HttpServletResponse response) {
        String userId = resolveOrCreateUserId(request, response);
        String repoFullName = owner.trim() + "/" + repo.trim();

        AuthorizationGrant grant = authService.authorizeRepository(userId, repoFullName);
        String requestedName = body != null && body.workspaceName() != null && !body.workspaceName().isBlank()
                ? body.workspaceName().trim()
                : defaultWorkspaceName(owner, repo);

        String installationToken = tokenService.getInstallationToken(grant.installationId());
        WorkspaceResponse created = workspaceService.createWithToken(
                requestedName, grant.cloneUrl(), installationToken);
        authService.recordWorkspaceBinding(
                created.name(), userId, grant.installationId(), grant.repoFullName(), grant.defaultBranch());

        return ResponseEntity.status(HttpStatus.CREATED).body(created);
    }

    @DeleteMapping("/connection")
    public ResponseEntity<Void> disconnect(HttpServletRequest request, HttpServletResponse response) {
        String userId = resolveOrCreateUserId(request, response);
        deviceFlowService.disconnect(userId);
        authService.disconnect(userId);
        return ResponseEntity.noContent().build();
    }

    private String resolveOrCreateUserId(HttpServletRequest request, HttpServletResponse response) {
        String headerUser = request.getHeader(USER_HEADER);
        if (headerUser != null && !headerUser.isBlank()) {
            return headerUser.trim();
        }
        if (request.getCookies() != null) {
            for (Cookie cookie : request.getCookies()) {
                if (SESSION_COOKIE.equals(cookie.getName())
                        && cookie.getValue() != null
                        && !cookie.getValue().isBlank()) {
                    return cookie.getValue().trim();
                }
            }
        }
        String newSessionId = UUID.randomUUID().toString();
        response.addHeader(HttpHeaders.SET_COOKIE, buildSessionCookie(newSessionId).toString());
        return newSessionId;
    }

    private static ResponseCookie buildSessionCookie(String sessionId) {
        return ResponseCookie.from(SESSION_COOKIE, sessionId)
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .maxAge(SESSION_MAX_AGE)
                .build();
    }

    private static String defaultWorkspaceName(String owner, String repo) {
        String combined = (owner.trim() + "__" + repo.trim())
                .replaceAll("[^A-Za-z0-9._-]", "-");
        return combined.length() > 100 ? combined.substring(0, 100) : combined;
    }

    public record RepositorySelectionRequest(List<String> repositories) {
    }

    public record CloneWorkspaceRequest(String workspaceName) {
    }

    public record CreateUserWorkspaceRequest(String workspaceName, String repoFullName, String branch) {
    }

    public record UserWorkspaceSummary(String name, String path, String repoFullName, String branch, boolean cloned) {
    }
}
