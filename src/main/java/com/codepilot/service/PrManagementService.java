package com.codepilot.service;

import com.codepilot.exception.GitHubAppException;
import com.codepilot.exception.GitHubAuthorizationException;
import com.codepilot.github.GitHubAppAuthService;
import com.codepilot.github.GitHubAppAuthService.AuthorizationGrant;
import com.codepilot.github.GitHubAppProperties;
import com.codepilot.github.GitHubDeviceFlowService;
import com.codepilot.github.GitHubInstallationStore.WorkspaceBinding;
import com.codepilot.github.GitHubInstallationTokenService;
import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.DeveloperResponse;
import com.codepilot.model.DeveloperResponse.VerificationReport;
import com.codepilot.model.PmResponse;
import com.codepilot.model.PrResult;
import com.codepilot.model.TesterResponse;
import com.codepilot.model.TesterStatus;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

/**
 * Deterministic PR Management Service (not an autonomous AI agent).
 * Uses short-lived GitHub App installation access tokens (never static PATs) and
 * enforces user-level repository authorization before pushing to a new feature branch
 * and opening a GitHub Pull Request. Never merges automatically, never pushes directly
 * to main/master, and never creates a PR when testing fails.
 */
@Service
public class PrManagementService {

    private static final Logger LOG = LoggerFactory.getLogger(PrManagementService.class);

    private static final long GIT_TIMEOUT_SECONDS = 60;
    private static final int MAX_OUTPUT_CHARS = 16_000;
    private static final int MAX_DIFF_CHARS_FOR_PROMPT = 12_000;
    private static final Set<String> PROTECTED_BRANCHES = Set.of("main", "master");

    private static final Pattern GITHUB_HTTPS_PATTERN =
            Pattern.compile("^https?://(?:[^@/]+@)?github\\.com/([^/\\s]+)/([^/\\s]+?)(?:\\.git)?/?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern GITHUB_SSH_PATTERN =
            Pattern.compile("^(?:ssh://)?git@github\\.com[:/]([^/\\s]+)/([^/\\s]+?)(?:\\.git)?/?$", Pattern.CASE_INSENSITIVE);

    private final WorkspaceService workspaceService;
    private final ChatClient chatClient;
    private final GitHubAppProperties properties;
    private final GitHubAppAuthService authService;
    private final GitHubInstallationTokenService tokenService;
    private final GitHubDeviceFlowService deviceFlowService;
    private final GitRunner gitRunner;
    private final GitHubPrClient gitHubPrClient;

    @Autowired
    public PrManagementService(
            WorkspaceService workspaceService,
            ChatClient.Builder chatClientBuilder,
            GitHubAppProperties properties,
            GitHubAppAuthService authService,
            GitHubInstallationTokenService tokenService,
            GitHubDeviceFlowService deviceFlowService) {
        this(
                workspaceService,
                chatClientBuilder.build(),
                properties,
                authService,
                tokenService,
                deviceFlowService,
                PrManagementService::executeGit,
                defaultGitHubClient(properties.apiBaseUrl()));
    }

    PrManagementService(
            WorkspaceService workspaceService,
            ChatClient chatClient,
            GitHubAppProperties properties,
            GitHubAppAuthService authService,
            GitHubInstallationTokenService tokenService,
            GitRunner gitRunner,
            GitHubPrClient gitHubPrClient) {
        this(workspaceService, chatClient, properties, authService, tokenService, null, gitRunner, gitHubPrClient);
    }

    PrManagementService(
            WorkspaceService workspaceService,
            ChatClient chatClient,
            GitHubAppProperties properties,
            GitHubAppAuthService authService,
            GitHubInstallationTokenService tokenService,
            GitHubDeviceFlowService deviceFlowService,
            GitRunner gitRunner,
            GitHubPrClient gitHubPrClient) {
        this.workspaceService = workspaceService;
        this.chatClient = chatClient;
        this.properties = properties;
        this.authService = authService;
        this.tokenService = tokenService;
        this.deviceFlowService = deviceFlowService;
        this.gitRunner = gitRunner;
        this.gitHubPrClient = gitHubPrClient;
    }

    /**
     * Creates a feature branch, commits and pushes verified workspace changes using the
     * workspace owner's authorized GitHub App installation, and opens a GitHub Pull Request.
     */
    public PrResult createPullRequest(
            String workspaceId,
            PmResponse pmResponse,
            ArchitectResponse architectResponse,
            DeveloperResponse developerResponse,
            TesterResponse testerResponse) {
        return createPullRequest(workspaceId, null, pmResponse, architectResponse, developerResponse, testerResponse);
    }

    /**
     * Overload allowing callers to pass the requesting user session ID for ownership enforcement.
     */
    public PrResult createPullRequest(
            String workspaceId,
            String requestingUserId,
            PmResponse pmResponse,
            ArchitectResponse architectResponse,
            DeveloperResponse developerResponse,
            TesterResponse testerResponse) {
        // Hard safety gate: never create a PR unless testing explicitly passed with host-verified results.
        String verificationBlockReason = checkTestingPassed(testerResponse);
        if (verificationBlockReason != null) {
            return PrResult.skipped("PR creation blocked: " + verificationBlockReason);
        }

        if (!properties.enabled()) {
            return PrResult.skipped("PR creation is disabled (codepilot.github.enabled=false).");
        }

        WorkspaceBinding binding = authService.getWorkspaceBinding(workspaceId).orElse(null);
        if (binding == null) {
            return PrResult.skipped(
                    "Workspace is not linked to a GitHub repository. Clone it from your GitHub dropdown to enable PR creation.");
        }

        boolean hasRepo = binding.repoFullName() != null && !binding.repoFullName().isBlank();
        boolean hasActiveDeviceToken = hasRepo
                && deviceFlowService != null
                && deviceFlowService.getUserToken(binding.userId()).isPresent();
        boolean useDeviceFlow = hasActiveDeviceToken
                || (hasRepo && binding.installationId() == 0L && deviceFlowService != null);

        AuthorizationGrant grant;
        if (useDeviceFlow) {
            if (requestingUserId != null && !requestingUserId.isBlank()
                    && !requestingUserId.equals(binding.userId())) {
                return PrResult.failed(null, null, null,
                        "You are not authorized to push changes or open a Pull Request for this workspace.");
            }
            if (deviceFlowService.getUserToken(binding.userId()).isEmpty()) {
                return PrResult.skipped(
                        "GitHub session expired. Reconnect with GitHub to create a Pull Request.");
            }
            grant = new AuthorizationGrant(
                    binding.userId(), 0L, binding.repoFullName(),
                    binding.defaultBranch() != null ? binding.defaultBranch() : "main",
                    "https://github.com/" + binding.repoFullName() + ".git");
        } else {
            if (!properties.isAppConfigured()) {
                return PrResult.skipped(
                        "GitHub session is not active. Disconnect and reconnect with GitHub to enable automated Pull Requests.");
            }
            try {
                grant = authService.authorizeWorkspaceForPr(workspaceId, requestingUserId);
            } catch (GitHubAuthorizationException | GitHubAppException ex) {
                return PrResult.failed(null, null, null, ex.getMessage());
            }
        }

        Path workspaceDir = workspaceService.resolveWorkspace(workspaceId);
        if (!Files.exists(workspaceDir.resolve(".git"))) {
            return PrResult.skipped("Workspace is not a Git repository; cannot create a Pull Request.");
        }

        GitCommandResult remoteResult = gitRunner.run(workspaceDir, List.of("git", "remote", "get-url", "origin"));
        if (remoteResult.exitCode() != 0 || remoteResult.output().isBlank()) {
            return PrResult.skipped("Workspace has no 'origin' Git remote configured.");
        }

        RepoSlug repo = parseGitHubRepo(remoteResult.output().trim());
        if (repo == null) {
            return PrResult.skipped("Origin remote is not a GitHub repository: " + remoteResult.output().trim());
        }

        String originFullName = repo.owner() + "/" + repo.name();
        if (!originFullName.equalsIgnoreCase(grant.repoFullName())) {
            return PrResult.failed(null, null, null,
                    "Workspace Git remote '" + originFullName
                            + "' does not match authorized GitHub App repository '" + grant.repoFullName() + "'.");
        }

        GitCommandResult statusResult = gitRunner.run(workspaceDir, List.of("git", "status", "--porcelain"));
        if (statusResult.exitCode() != 0) {
            return PrResult.failed(null, null, null,
                    "Failed to inspect git status: " + sanitize(statusResult.output(), null, null));
        }
        if (statusResult.output().isBlank()) {
            return PrResult.skipped("No workspace changes to commit or open a Pull Request for.");
        }

        String baseBranch = resolveBaseBranch(workspaceDir, grant.defaultBranch());
        String featureBranch = buildFeatureBranchName(pmResponse != null ? pmResponse.featureName() : workspaceId);

        if (isProtectedBranch(featureBranch) || featureBranch.equalsIgnoreCase(baseBranch)) {
            return PrResult.failed(featureBranch, baseBranch, null,
                    "Refusing to push directly to protected/base branch: " + featureBranch);
        }

        GitCommandResult checkoutResult = gitRunner.run(workspaceDir, List.of("git", "checkout", "-b", featureBranch));
        if (checkoutResult.exitCode() != 0) {
            return PrResult.failed(featureBranch, baseBranch, null,
                    "Failed to create feature branch '" + featureBranch + "': "
                            + sanitize(checkoutResult.output(), null, null));
        }

        GitCommandResult addResult = gitRunner.run(workspaceDir, List.of("git", "add", "-A"));
        if (addResult.exitCode() != 0) {
            return PrResult.failed(featureBranch, baseBranch, null,
                    "Failed to stage changes: " + sanitize(addResult.output(), null, null));
        }

        GitCommandResult diffStatResult = gitRunner.run(workspaceDir, List.of("git", "diff", "--cached", "--stat"));
        GitCommandResult diffResult = gitRunner.run(workspaceDir, List.of("git", "diff", "--cached"));
        String diffPreview = truncate(diffResult.output(), MAX_DIFF_CHARS_FOR_PROMPT);

        PrDraft draft = generatePrDraft(pmResponse, architectResponse, developerResponse, testerResponse,
                diffStatResult.output(), diffPreview);

        GitCommandResult commitResult = gitRunner.run(workspaceDir, List.of("git", "commit", "-m", draft.title()));
        if (commitResult.exitCode() != 0) {
            return PrResult.failed(featureBranch, baseBranch, null,
                    "Failed to commit changes: " + sanitize(commitResult.output(), null, null));
        }

        GitCommandResult shaResult = gitRunner.run(workspaceDir, List.of("git", "rev-parse", "HEAD"));
        String commitSha = shaResult.exitCode() == 0 ? shaResult.output().trim() : null;

        // Extra defensive guard right before push: never push to main/master.
        if (isProtectedBranch(featureBranch)) {
            return PrResult.failed(featureBranch, baseBranch, commitSha,
                    "Refusing to push directly to protected branch: " + featureBranch);
        }

        // Obtain a short-lived token right before push and PR creation (in-memory only).
        String accessToken;
        if (useDeviceFlow) {
            accessToken = deviceFlowService.getUserToken(grant.userId()).orElse(null);
            if (accessToken == null || accessToken.isBlank()) {
                return PrResult.failed(featureBranch, baseBranch, commitSha,
                        "GitHub session expired. Reconnect with GitHub to push and open a Pull Request.");
            }
        } else {
            try {
                accessToken = tokenService.getInstallationToken(grant.installationId());
            } catch (GitHubAppException ex) {
                return PrResult.failed(featureBranch, baseBranch, commitSha, ex.getMessage());
            }
        }
        String basicCredential = Base64.getEncoder()
                .encodeToString(("x-access-token:" + accessToken).getBytes(StandardCharsets.UTF_8));

        List<String> pushCommand = buildAuthenticatedPushCommand(
                remoteResult.output().trim(), featureBranch, basicCredential);
        GitCommandResult pushResult = gitRunner.run(workspaceDir, pushCommand);
        if (pushResult.exitCode() != 0) {
            return PrResult.failed(featureBranch, baseBranch, commitSha,
                    "Failed to push feature branch '" + featureBranch + "': "
                            + sanitize(pushResult.output(), accessToken, basicCredential));
        }

        try {
            GitHubPrResponse prResponse = gitHubPrClient.createPullRequest(
                    repo.owner(),
                    repo.name(),
                    draft.title(),
                    draft.description(),
                    featureBranch,
                    baseBranch,
                    accessToken);
            LOG.info("Created GitHub PR #{} ({}) for branch {}", prResponse.number(), prResponse.htmlUrl(), featureBranch);
            return new PrResult(
                    true,
                    "CREATED",
                    featureBranch,
                    baseBranch,
                    commitSha,
                    prResponse.number(),
                    prResponse.htmlUrl(),
                    draft.title(),
                    draft.description(),
                    "Pull Request #" + prResponse.number() + " created successfully (not auto-merged).");
        } catch (RuntimeException ex) {
            return PrResult.failed(featureBranch, baseBranch, commitSha,
                    "Branch pushed, but GitHub PR creation failed: "
                            + sanitize(ex.getMessage(), accessToken, basicCredential));
        }
    }

    private String checkTestingPassed(TesterResponse testerResponse) {
        if (testerResponse == null) {
            return "Tester Agent has not run.";
        }
        if (testerResponse.status() != TesterStatus.PASSED) {
            return "Tester Agent status is " + testerResponse.status() + ".";
        }
        VerificationReport report = testerResponse.testExecutionReport();
        if (report == null) {
            return "Missing host-verified test execution report.";
        }
        if (!report.testsAttempted() || !report.testsSucceeded()) {
            return "Test suite did not pass.";
        }
        if (report.failedTests() > 0 || report.errorTests() > 0) {
            return "Test suite reported failures or errors.";
        }
        if (report.buildAttempted() && !report.buildSucceeded()) {
            return "Build verification did not succeed.";
        }
        return null;
    }

    private String resolveBaseBranch(Path workspaceDir, String repoDefaultBranch) {
        if (!properties.baseBranch().isBlank()) {
            return properties.baseBranch();
        }
        GitCommandResult originHead = gitRunner.run(
                workspaceDir, List.of("git", "symbolic-ref", "--short", "refs/remotes/origin/HEAD"));
        if (originHead.exitCode() == 0 && !originHead.output().isBlank()) {
            String ref = originHead.output().trim();
            int slash = ref.indexOf('/');
            return slash >= 0 ? ref.substring(slash + 1) : ref;
        }
        if (repoDefaultBranch != null && !repoDefaultBranch.isBlank()) {
            return repoDefaultBranch.trim();
        }
        GitCommandResult current = gitRunner.run(workspaceDir, List.of("git", "rev-parse", "--abbrev-ref", "HEAD"));
        if (current.exitCode() == 0 && !current.output().isBlank() && !"HEAD".equals(current.output().trim())) {
            return current.output().trim();
        }
        return "main";
    }

    private PrDraft generatePrDraft(
            PmResponse pmResponse,
            ArchitectResponse architectResponse,
            DeveloperResponse developerResponse,
            TesterResponse testerResponse,
            String diffStat,
            String diffPreview) {
        String featureName = pmResponse != null ? pmResponse.featureName() : "CodePilot Feature";
        String pmSummary = pmResponse != null ? pmResponse.summary() : "";
        String archSummary = architectResponse != null ? architectResponse.architectureSummary() : "";
        String devSummary = developerResponse != null ? developerResponse.summary() : "";
        VerificationReport report = testerResponse != null ? testerResponse.testExecutionReport() : null;
        String testSummary = report != null
                ? String.format("Total: %d, Passed: %d, Failures: %d, Errors: %d, Skipped: %d",
                        report.totalTests(), report.passedTests(), report.failedTests(), report.errorTests(), report.skippedTests())
                : "Tests passed.";

        try {
            PrDraft generated = chatClient.prompt()
                    .system("""
                            Write a concise, professional GitHub Pull Request title and Markdown description
                            based strictly on the supplied summaries, diff stat, and diff preview.
                            - Title: imperative style, under 72 characters, no quotes or trailing period.
                            - Description: include ## Summary, ## Changes, and ## Testing sections.
                            - Never invent facts or include secrets.
                            Return only the structured PrDraft JSON.
                            """)
                    .user(u -> u.text("""
                            Feature: {featureName}
                            PM Summary: {pmSummary}
                            Architecture Summary: {archSummary}
                            Developer Summary: {devSummary}
                            Test Results: {testSummary}

                            Diff Stat:
                            {diffStat}

                            Diff Preview:
                            {diffPreview}
                            """)
                            .param("featureName", featureName)
                            .param("pmSummary", pmSummary)
                            .param("archSummary", archSummary)
                            .param("devSummary", devSummary)
                            .param("testSummary", testSummary)
                            .param("diffStat", diffStat != null ? diffStat : "")
                            .param("diffPreview", diffPreview != null ? diffPreview : ""))
                    .call()
                    .entity(PrDraft.class);

            if (generated != null && generated.title() != null && !generated.title().isBlank()
                    && generated.description() != null && !generated.description().isBlank()) {
                return new PrDraft(sanitizeTitle(generated.title()), generated.description().trim());
            }
        } catch (RuntimeException ex) {
            LOG.warn("LLM PR draft generation failed; falling back to deterministic description: {}", ex.getMessage());
        }

        String fallbackTitle = sanitizeTitle("feat: " + featureName);
        String fallbackBody = """
                ## Summary
                %s

                ## Changes
                %s

                ## Testing
                %s
                """.formatted(
                pmSummary.isBlank() ? featureName : pmSummary,
                devSummary.isBlank() ? "Implemented changes in workspace." : devSummary,
                testSummary).trim();
        return new PrDraft(fallbackTitle, fallbackBody);
    }

    private static List<String> buildAuthenticatedPushCommand(
            String remoteUrl, String featureBranch, String basicCredential) {
        List<String> command = new ArrayList<>();
        command.add("git");
        if (remoteUrl.toLowerCase(Locale.ROOT).startsWith("https://")) {
            command.add("-c");
            command.add("http.https://github.com/.extraheader=AUTHORIZATION: basic " + basicCredential);
        }
        command.add("push");
        command.add("-u");
        command.add("origin");
        command.add(featureBranch);
        return command;
    }

    static RepoSlug parseGitHubRepo(String remoteUrl) {
        if (remoteUrl == null || remoteUrl.isBlank()) {
            return null;
        }
        String trimmed = remoteUrl.trim();
        Matcher https = GITHUB_HTTPS_PATTERN.matcher(trimmed);
        if (https.matches()) {
            return new RepoSlug(https.group(1), https.group(2));
        }
        Matcher ssh = GITHUB_SSH_PATTERN.matcher(trimmed);
        if (ssh.matches()) {
            return new RepoSlug(ssh.group(1), ssh.group(2));
        }
        return null;
    }

    private static String buildFeatureBranchName(String featureName) {
        String slug = (featureName == null ? "" : featureName.trim().toLowerCase(Locale.ROOT))
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        if (slug.isEmpty()) {
            slug = "update";
        }
        if (slug.length() > 40) {
            slug = slug.substring(0, 40).replaceAll("-+$", "");
        }
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        return "codepilot/" + slug + "-" + suffix;
    }

    private static boolean isProtectedBranch(String branch) {
        return branch == null || branch.isBlank()
                || PROTECTED_BRANCHES.contains(branch.trim().toLowerCase(Locale.ROOT));
    }

    private static String sanitizeTitle(String title) {
        String cleaned = title.replaceAll("\\R+", " ").trim();
        if (cleaned.endsWith(".")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
        }
        return cleaned.length() <= 72 ? cleaned : cleaned.substring(0, 72).trim();
    }

    private static String sanitize(String text, String secretToken, String secretBasic) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String cleaned = text.trim();
        if (secretToken != null && !secretToken.isEmpty()) {
            cleaned = cleaned.replace(secretToken, "***");
        }
        if (secretBasic != null && !secretBasic.isEmpty()) {
            cleaned = cleaned.replace(secretBasic, "***");
        }
        return cleaned;
    }

    private static String truncate(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        return text.substring(0, maxChars) + "\n...(truncated)";
    }

    private static GitHubPrClient defaultGitHubClient(String apiBaseUrl) {
        String normalizedBase = (apiBaseUrl == null || apiBaseUrl.isBlank()
                ? "https://api.github.com" : apiBaseUrl.trim()).replaceAll("/+$", "");
        RestClient restClient = RestClient.builder()
                .baseUrl(normalizedBase)
                .defaultHeader("Accept", "application/vnd.github+json")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                .defaultHeader("User-Agent", "CodePilot")
                .build();

        return (owner, repo, title, body, head, base, token) -> {
            Map<?, ?> response = restClient.post()
                    .uri("/repos/{owner}/{repo}/pulls", owner, repo)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + token)
                    .body(Map.of(
                            "title", title,
                            "body", body,
                            "head", head,
                            "base", base))
                    .retrieve()
                    .body(Map.class);
            if (response == null || response.get("html_url") == null) {
                throw new IllegalStateException("GitHub API response did not include html_url.");
            }
            Object numObj = response.get("number");
            Integer number = numObj instanceof Number n ? n.intValue() : null;
            return new GitHubPrResponse(number, response.get("html_url").toString());
        };
    }

    private static GitCommandResult executeGit(Path workingDir, List<String> command) {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workingDir.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");

        Process process;
        try {
            process = pb.start();
        } catch (IOException ex) {
            return new GitCommandResult(-1, "Failed to start git process: " + ex.getMessage());
        }

        StringBuilder output = new StringBuilder();
        Thread reader = new Thread(() -> readStreamBounded(process.getInputStream(), output), "git-pr-output");
        reader.setDaemon(true);
        reader.start();

        boolean finished;
        try {
            finished = process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return new GitCommandResult(-1, "Git command interrupted.");
        }

        if (!finished) {
            process.destroyForcibly();
            joinQuietly(reader);
            return new GitCommandResult(-1, "Git command timed out after " + GIT_TIMEOUT_SECONDS + " seconds.");
        }

        joinQuietly(reader);
        return new GitCommandResult(process.exitValue(), output.toString().stripTrailing());
    }

    private static void readStreamBounded(InputStream inputStream, StringBuilder target) {
        byte[] buffer = new byte[2048];
        try (InputStream in = inputStream) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (target.length() < MAX_OUTPUT_CHARS) {
                    String chunk = new String(buffer, 0, read, StandardCharsets.UTF_8);
                    int remaining = MAX_OUTPUT_CHARS - target.length();
                    target.append(chunk.length() <= remaining ? chunk : chunk.substring(0, remaining));
                }
            }
        } catch (IOException ignored) {
            // Stream closed on process exit.
        }
    }

    private static void joinQuietly(Thread thread) {
        try {
            thread.join(2000);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    public record PrDraft(String title, String description) {
    }

    record RepoSlug(String owner, String name) {
    }

    record GitCommandResult(int exitCode, String output) {
    }

    record GitHubPrResponse(Integer number, String htmlUrl) {
    }

    @FunctionalInterface
    interface GitRunner {
        GitCommandResult run(Path workingDir, List<String> command);
    }

    @FunctionalInterface
    interface GitHubPrClient {
        GitHubPrResponse createPullRequest(
                String owner, String repo, String title, String body, String head, String base, String token);
    }
}
