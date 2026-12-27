package com.codepilot.service;

import com.codepilot.exception.GitCloneException;
import com.codepilot.exception.WorkspaceAlreadyExistsException;
import com.codepilot.exception.WorkspaceNotFoundException;
import com.codepilot.model.WorkspaceResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Manages workspace directories under the configured root path, optionally cloning a Git repository into them.
 */
@Service
public class WorkspaceService {

    private static final int MAX_NAME_LENGTH = 100;
    private static final int MAX_GIT_URL_LENGTH = 2048;
    private static final int MAX_ERROR_OUTPUT_LENGTH = 4096;
    private static final long CLONE_TIMEOUT_SECONDS = 120;

    private static final Pattern SAFE_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]*$");
    private static final Pattern SCP_GIT_URL_PATTERN =
            Pattern.compile("^[A-Za-z0-9._-]+@[A-Za-z0-9.-]+:[A-Za-z0-9._~/-]+$");
    private static final Pattern WHITESPACE_OR_CONTROL_PATTERN = Pattern.compile("[\\s\\p{Cntrl}]");
    private static final Set<String> ALLOWED_SCHEMES = Set.of("https", "http", "ssh", "git");

    private final Path rootDir;
    private final GitCloneExecutor gitCloneExecutor;
    private final ConcurrentHashMap<String, Path> localWorkspaces = new ConcurrentHashMap<>();

    @Autowired
    public WorkspaceService(@Value("${codepilot.workspace.root-dir:workspace}") String rootDir) {
        this(Path.of(rootDir), WorkspaceService::executeGitClone);
    }

    public WorkspaceService(Path rootDir) {
        this(rootDir, WorkspaceService::executeGitClone);
    }

    WorkspaceService(Path rootDir, GitCloneExecutor gitCloneExecutor) {
        this.rootDir = rootDir.toAbsolutePath().normalize();
        this.gitCloneExecutor = gitCloneExecutor;
    }

    /**
     * Creates a workspace directory at {@code <rootDir>/<name>}. When {@code gitUrl} is provided,
     * clones that repository directly into the workspace directory; otherwise creates a blank directory.
     *
     * @param name   safe workspace directory name
     * @param gitUrl optional Git repository URL to clone
     * @return details of the created workspace
     */
    public WorkspaceResponse create(String name, String gitUrl) {
        return createWithToken(name, gitUrl, null);
    }

    public WorkspaceResponse createWithToken(String name, String gitUrl, String accessToken) {
        return createWithToken(name, gitUrl, accessToken, null);
    }

    /**
     * Creates a workspace directory, optionally checks out a specific remote {@code branch}, and
     * passes any HTTPS credential solely via a one-shot Git command header (never saved to
     * {@code .git/config} and redacted from error messages).
     */
    public WorkspaceResponse createWithToken(String name, String gitUrl, String accessToken, String branch) {
        String validName = validateName(name);
        String validGitUrl = normalizeAndValidateGitUrl(gitUrl);
        String validBranch = normalizeAndValidateBranch(branch);

        Path targetDir = rootDir.resolve(validName).normalize();
        if (!targetDir.startsWith(rootDir) || targetDir.equals(rootDir)) {
            throw new IllegalArgumentException("Unsafe workspace name: " + name);
        }

        if (Files.exists(targetDir)) {
            throw new WorkspaceAlreadyExistsException("Workspace already exists: " + validName);
        }

        ensureRootDirectoryExists();

        if (validGitUrl == null) {
            createBlankDirectory(targetDir, validName);
            return new WorkspaceResponse(validName, targetDir.toString(), null, false);
        }

        try {
            if (accessToken != null && !accessToken.isBlank()) {
                executeAuthenticatedGitClone(validGitUrl, targetDir, accessToken.trim(), validBranch);
            } else if (validBranch != null) {
                executeGitCloneCommand(
                        List.of("git", "clone", "--branch", validBranch, "--", validGitUrl, targetDir.toString()),
                        null, null);
            } else {
                gitCloneExecutor.cloneRepository(validGitUrl, targetDir);
            }
        } catch (RuntimeException ex) {
            deleteQuietly(targetDir);
            throw ex;
        }

        return new WorkspaceResponse(validName, targetDir.toString(), validGitUrl, true);
    }

    /**
     * Lists all available workspaces directly inside the configured root directory.
     *
     * @return sorted list of workspace summaries
     */
    public List<WorkspaceResponse> listWorkspaces() {
        if (!Files.isDirectory(rootDir)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(rootDir)) {
            return entries
                    .filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .map(dir -> {
                        String name = dir.getFileName().toString();
                        boolean isGitRepo = Files.exists(dir.resolve(".git"));
                        return new WorkspaceResponse(name, dir.toAbsolutePath().normalize().toString(), null, isGitRepo);
                    })
                    .toList();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to list workspaces under: " + rootDir, ex);
        }
    }

    /**
     * Registers an existing local directory (for CLI / terminal usage such as running {@code codepilot}
     * inside a VS Code project folder) under a deterministic safe workspace ID while preserving
     * strict path-traversal confinement inside that directory for all agent tools.
     */
    public WorkspaceResponse registerLocalDirectory(String directoryPath) {
        if (directoryPath == null || directoryPath.isBlank()) {
            throw new IllegalArgumentException("Directory path cannot be empty.");
        }
        Path candidate = Path.of(directoryPath.trim()).toAbsolutePath().normalize();
        if (!Files.isDirectory(candidate)) {
            throw new WorkspaceNotFoundException("Directory not found: " + candidate);
        }
        Path realDir;
        try {
            realDir = candidate.toRealPath();
        } catch (IOException ex) {
            throw new WorkspaceNotFoundException("Directory is not accessible: " + candidate);
        }
        if (realDir.getParent() == null) {
            throw new IllegalArgumentException("Refusing to register filesystem root as a workspace.");
        }

        String id = buildLocalWorkspaceId(realDir);
        localWorkspaces.put(id, realDir);
        boolean isGitRepo = Files.exists(realDir.resolve(".git"));
        return new WorkspaceResponse(id, realDir.toString(), null, isGitRepo);
    }

    /**
     * Validates and resolves an existing workspace directory by its ID/name.
     *
     * @param workspaceId workspace directory name under the configured root path, or a registered local ID
     * @return absolute normalized path to the existing workspace directory
     */
    public Path resolveWorkspace(String workspaceId) {
        String validName = validateName(workspaceId);
        Path registeredLocal = localWorkspaces.get(validName);
        if (registeredLocal != null) {
            if (!Files.isDirectory(registeredLocal)) {
                localWorkspaces.remove(validName);
                throw new WorkspaceNotFoundException("Workspace directory no longer exists: " + validName);
            }
            try {
                Path realTarget = registeredLocal.toRealPath();
                if (!realTarget.equals(registeredLocal)) {
                    throw new WorkspaceNotFoundException("Workspace directory changed unexpectedly: " + validName);
                }
                return realTarget;
            } catch (IOException ex) {
                throw new WorkspaceNotFoundException("Workspace not found: " + validName);
            }
        }

        Path targetDir = rootDir.resolve(validName).normalize();
        if (!targetDir.startsWith(rootDir) || targetDir.equals(rootDir)) {
            throw new IllegalArgumentException("Unsafe workspace ID: " + workspaceId);
        }
        if (!Files.isDirectory(rootDir) || !Files.isDirectory(targetDir)) {
            throw new WorkspaceNotFoundException("Workspace not found: " + validName);
        }
        try {
            Path realRoot = rootDir.toRealPath();
            Path realTarget = targetDir.toRealPath();
            if (!realRoot.equals(realTarget.getParent())
                    || !realTarget.getFileName().toString().equals(validName)) {
                throw new WorkspaceNotFoundException("Workspace not found: " + validName);
            }
            return realTarget;
        } catch (IOException ex) {
            throw new WorkspaceNotFoundException("Workspace not found: " + validName);
        }
    }

    private static String buildLocalWorkspaceId(Path realDir) {
        String folder = realDir.getFileName() != null ? realDir.getFileName().toString() : "project";
        String sanitized = folder.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9._-]+", "-")
                .replaceAll("^-+|-+$", "");
        if (sanitized.isEmpty()) {
            sanitized = "project";
        }
        if (sanitized.length() > 60) {
            sanitized = sanitized.substring(0, 60).replaceAll("-+$", "");
        }
        String hash;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(realDir.toString().getBytes(StandardCharsets.UTF_8));
            hash = HexFormat.of().formatHex(digest).substring(0, 8);
        } catch (NoSuchAlgorithmException ex) {
            hash = Integer.toHexString(realDir.toString().hashCode());
        }
        return "local-" + sanitized + "-" + hash;
    }

    private String validateName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Workspace name cannot be empty.");
        }
        String trimmed = name.trim();
        if (trimmed.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException(
                    "Workspace name exceeds maximum allowed length of " + MAX_NAME_LENGTH + " characters.");
        }
        if (!SAFE_NAME_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "Workspace name must start with a letter or digit and contain only letters, digits, '.', '_', or '-'.");
        }
        return trimmed;
    }

    private String normalizeAndValidateGitUrl(String gitUrl) {
        if (gitUrl == null || gitUrl.isBlank()) {
            return null;
        }
        String trimmed = gitUrl.trim();
        if (trimmed.length() > MAX_GIT_URL_LENGTH) {
            throw new IllegalArgumentException(
                    "Git URL exceeds maximum allowed length of " + MAX_GIT_URL_LENGTH + " characters.");
        }
        if (trimmed.startsWith("-")) {
            throw new IllegalArgumentException("Invalid Git URL: must not start with '-'.");
        }
        if (WHITESPACE_OR_CONTROL_PATTERN.matcher(trimmed).find()) {
            throw new IllegalArgumentException("Invalid Git URL: must not contain whitespace or control characters.");
        }

        if (SCP_GIT_URL_PATTERN.matcher(trimmed).matches()) {
            return trimmed;
        }

        try {
            URI uri = new URI(trimmed);
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
            if (!ALLOWED_SCHEMES.contains(scheme) || uri.getHost() == null || uri.getHost().isBlank()) {
                throw new IllegalArgumentException(
                        "Unsupported Git URL scheme. Allowed formats: https://, http://, ssh://, git://, or user@host:repo.");
            }
            return trimmed;
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("Invalid Git URL: " + ex.getReason());
        }
    }

    private void ensureRootDirectoryExists() {
        try {
            Files.createDirectories(rootDir);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to create workspace root directory: " + rootDir, ex);
        }
    }

    private void createBlankDirectory(Path targetDir, String name) {
        try {
            Files.createDirectory(targetDir);
        } catch (java.nio.file.FileAlreadyExistsException ex) {
            throw new WorkspaceAlreadyExistsException("Workspace already exists: " + name);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to create workspace directory: " + targetDir, ex);
        }
    }

    private static String normalizeAndValidateBranch(String branch) {
        if (branch == null || branch.isBlank()) {
            return null;
        }
        String trimmed = branch.trim();
        if (trimmed.length() > 200) {
            throw new IllegalArgumentException("Branch name exceeds maximum allowed length of 200 characters.");
        }
        if (trimmed.startsWith("-") || trimmed.contains("..") || trimmed.endsWith(".lock")
                || WHITESPACE_OR_CONTROL_PATTERN.matcher(trimmed).find()) {
            throw new IllegalArgumentException("Invalid Git branch name: " + trimmed);
        }
        return trimmed;
    }

    private static void executeGitClone(String gitUrl, Path targetDir) {
        executeGitCloneCommand(List.of("git", "clone", "--", gitUrl, targetDir.toString()), null, null);
    }

    private static void executeAuthenticatedGitClone(
            String gitUrl, Path targetDir, String accessToken, String branch) {
        String basic = Base64.getEncoder()
                .encodeToString(("x-access-token:" + accessToken).getBytes(StandardCharsets.UTF_8));
        List<String> command = new ArrayList<>();
        command.add("git");
        if (gitUrl.toLowerCase(Locale.ROOT).startsWith("https://github.com/")) {
            command.add("-c");
            command.add("http.https://github.com/.extraheader=AUTHORIZATION: basic " + basic);
        }
        command.add("clone");
        if (branch != null) {
            command.add("--branch");
            command.add(branch);
        }
        command.add("--");
        command.add(gitUrl);
        command.add(targetDir.toString());
        executeGitCloneCommand(command, accessToken, basic);
    }

    private static void executeGitCloneCommand(List<String> command, String secretToken, String secretBasic) {
        ProcessBuilder processBuilder = new ProcessBuilder(command);
        processBuilder.redirectErrorStream(true);
        processBuilder.environment().put("GIT_TERMINAL_PROMPT", "0");

        Process process;
        try {
            process = processBuilder.start();
        } catch (IOException ex) {
            throw new GitCloneException("Failed to start git clone process.", ex);
        }

        StringBuilder output = new StringBuilder();
        Thread readerThread = new Thread(() -> readStreamBounded(process.getInputStream(), output), "git-clone-output");
        readerThread.setDaemon(true);
        readerThread.start();

        boolean finished;
        try {
            finished = process.waitFor(CLONE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new GitCloneException("Git clone was interrupted.", ex);
        }

        if (!finished) {
            process.destroyForcibly();
            joinQuietly(readerThread);
            throw new GitCloneException("Git clone timed out after " + CLONE_TIMEOUT_SECONDS + " seconds.");
        }

        joinQuietly(readerThread);
        int exitCode = process.exitValue();
        if (exitCode != 0) {
            String details = redact(output.toString().trim(), secretToken, secretBasic);
            String message = details.isEmpty()
                    ? "Git clone failed with exit code " + exitCode + "."
                    : "Git clone failed with exit code " + exitCode + ": " + details;
            throw new GitCloneException(message);
        }
    }

    private static String redact(String text, String secretToken, String secretBasic) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String cleaned = text;
        if (secretToken != null && !secretToken.isEmpty()) {
            cleaned = cleaned.replace(secretToken, "***");
        }
        if (secretBasic != null && !secretBasic.isEmpty()) {
            cleaned = cleaned.replace(secretBasic, "***");
        }
        return cleaned;
    }

    private static void readStreamBounded(InputStream inputStream, StringBuilder target) {
        byte[] buffer = new byte[1024];
        try (InputStream in = inputStream) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (target.length() < MAX_ERROR_OUTPUT_LENGTH) {
                    String chunk = new String(buffer, 0, read, StandardCharsets.UTF_8);
                    int remaining = MAX_ERROR_OUTPUT_LENGTH - target.length();
                    target.append(chunk.length() <= remaining ? chunk : chunk.substring(0, remaining));
                }
            }
        } catch (IOException ignored) {
            // Stream closed when process exits or is destroyed.
        }
    }

    private static void joinQuietly(Thread thread) {
        try {
            thread.join(2000);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static void deleteQuietly(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // Best-effort cleanup of failed clone artifacts.
                }
            });
        } catch (IOException ignored) {
            // Best-effort cleanup of failed clone artifacts.
        }
    }

    @FunctionalInterface
    interface GitCloneExecutor {
        void cloneRepository(String gitUrl, Path targetDir);
    }
}
