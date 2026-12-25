package com.codepilot.tools;

import com.codepilot.graph.PipelineEventBus;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Workspace-scoped write and Git diff tools restricted exclusively to the Developer Agent.
 * Must NEVER be exposed to the PM Agent or Tech Architect Agent.
 */
public class WorkspaceWriteTools {

    private static final int MAX_WRITE_BYTES = 1_000_000;
    private static final int MAX_PATCH_BYTES = 500_000;
    private static final int MAX_DIFF_CHARS = 100_000;
    private static final int MAX_COMMAND_OUTPUT_CHARS = 8_192;
    private static final long GIT_TIMEOUT_SECONDS = 30;

    private static final Pattern DIFF_GIT_HEADER = Pattern.compile("^diff --git\\s+a/(.+?)\\s+b/(.+)$");
    private static final Pattern DIFF_FILE_HEADER = Pattern.compile("^(?:---\\s+[ab]/|\\+\\+\\+\\s+[ab]/|rename from\\s+|rename to\\s+|copy from\\s+|copy to\\s+)(.+)$");
    private static final Pattern DIFF_RAW_HEADER = Pattern.compile("^(?:---|\\+\\+\\+)\\s+(\\S+)");

    private final Path workspaceRoot;
    private final Path realWorkspaceRoot;

    public WorkspaceWriteTools(Path workspaceRoot) {
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        try {
            this.realWorkspaceRoot = this.workspaceRoot.toRealPath();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to resolve workspace root: " + this.workspaceRoot, ex);
        }
    }

    @Tool(
            name = "create_file",
            description = "Create a new UTF-8 text file inside the workspace. Creates missing parent directories. "
                    + "Fails if the file already exists (use update_file to modify existing files)."
    )
    public WriteResult createFile(
            @ToolParam(required = true, description = "Relative file path from the workspace root.")
            String path,
            @ToolParam(required = true, description = "Complete UTF-8 content to write to the new file.")
            String content) {
        if (content == null) {
            throw new IllegalArgumentException("File content cannot be null.");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        validateWriteSize(bytes.length, path);

        Path target = resolveSafeWritablePath(path);
        String relPath = toRelativePosix(target);

        if (Files.exists(target)) {
            throw new IllegalArgumentException("File already exists (use update_file instead): " + relPath);
        }

        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
                ensureRealPathWithinWorkspace(parent, path);
            }
            Files.write(target, bytes);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to create file: " + relPath, ex);
        }

        PipelineEventBus.emitTool("create_file", relPath);
        PipelineEventBus.emitFileChanged(relPath, "CREATED");
        return new WriteResult(relPath, "CREATED", bytes.length, "Created file " + relPath);
    }

    @Tool(
            name = "update_file",
            description = "Replace the full content of an existing UTF-8 text file inside the workspace. "
                    + "Fails if the file does not exist (use create_file for new files)."
    )
    public WriteResult updateFile(
            @ToolParam(required = true, description = "Relative path of the existing file from the workspace root.")
            String path,
            @ToolParam(required = true, description = "Updated complete UTF-8 file content.")
            String content) {
        if (content == null) {
            throw new IllegalArgumentException("File content cannot be null.");
        }
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        validateWriteSize(bytes.length, path);

        Path target = resolveSafeWritablePath(path);
        String relPath = toRelativePosix(target);

        if (!Files.isRegularFile(target)) {
            throw new IllegalArgumentException("File does not exist (use create_file for new files): " + relPath);
        }

        try {
            Files.write(target, bytes);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to update file: " + relPath, ex);
        }

        PipelineEventBus.emitTool("update_file", relPath);
        PipelineEventBus.emitFileChanged(relPath, "UPDATED");
        return new WriteResult(relPath, "UPDATED", bytes.length, "Updated file " + relPath);
    }

    @Tool(
            name = "delete_file",
            description = "Delete an existing regular file inside the workspace. Refuses to delete directories or .git internals."
    )
    public WriteResult deleteFile(
            @ToolParam(required = true, description = "Relative path of the file to delete from the workspace root.")
            String path) {
        Path target = resolveSafeWritablePath(path);
        String relPath = toRelativePosix(target);

        if (!Files.isRegularFile(target)) {
            throw new IllegalArgumentException("File does not exist or is not a regular file: " + relPath);
        }

        try {
            Files.delete(target);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to delete file: " + relPath, ex);
        }

        PipelineEventBus.emitTool("delete_file", relPath);
        PipelineEventBus.emitFileChanged(relPath, "DELETED");
        return new WriteResult(relPath, "DELETED", 0, "Deleted file " + relPath);
    }

    @Tool(
            name = "apply_patch",
            description = "Apply a unified code diff patch inside the workspace using git apply. "
                    + "Validates all target paths and checks patch cleanliness before modifying any files."
    )
    public PatchResult applyPatch(
            @ToolParam(required = true, description = "Unified diff patch text (e.g., from diff -u or git diff).")
            String patch) {
        if (patch == null || patch.isBlank()) {
            throw new IllegalArgumentException("Patch cannot be empty.");
        }
        String normalizedPatch = patch.endsWith("\n") ? patch : patch + "\n";
        byte[] patchBytes = normalizedPatch.getBytes(StandardCharsets.UTF_8);
        if (patchBytes.length > MAX_PATCH_BYTES) {
            throw new IllegalArgumentException("Patch exceeds maximum allowed size of " + MAX_PATCH_BYTES + " bytes.");
        }

        Set<String> touchedPaths = extractAndValidatePatchPaths(normalizedPatch);

        CommandResult checkResult = runGitCommand(
                List.of("git", "apply", "--whitespace=nowarn", "--check", "-"),
                patchBytes,
                MAX_COMMAND_OUTPUT_CHARS);
        if (checkResult.exitCode() != 0) {
            throw new IllegalArgumentException("Patch failed validation and was not applied: " + checkResult.output());
        }

        CommandResult applyResult = runGitCommand(
                List.of("git", "apply", "--whitespace=nowarn", "-"),
                patchBytes,
                MAX_COMMAND_OUTPUT_CHARS);
        if (applyResult.exitCode() != 0) {
            throw new IllegalStateException("Failed to apply patch: " + applyResult.output());
        }

        PipelineEventBus.emitTool("apply_patch", String.join(", ", touchedPaths));
        for (String touched : touchedPaths) {
            PipelineEventBus.emitFileChanged(touched, "PATCHED");
        }
        return new PatchResult(true, List.copyOf(touchedPaths), applyResult.output());
    }

    @Tool(
            name = "move_file",
            description = "Move or rename a regular file inside the workspace. Creates missing destination parent directories."
    )
    public MoveResult moveFile(
            @ToolParam(required = true, description = "Relative path of the existing source file.")
            String sourcePath,
            @ToolParam(required = true, description = "Relative destination path inside the workspace.")
            String targetPath) {
        Path source = resolveSafeWritablePath(sourcePath);
        Path target = resolveSafeWritablePath(targetPath);
        String relSource = toRelativePosix(source);
        String relTarget = toRelativePosix(target);

        if (!Files.isRegularFile(source)) {
            throw new IllegalArgumentException("Source file does not exist or is not a regular file: " + relSource);
        }
        if (Files.exists(target)) {
            throw new IllegalArgumentException("Destination path already exists: " + relTarget);
        }

        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
                ensureRealPathWithinWorkspace(parent, targetPath);
            }
            Files.move(source, target);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to move file from " + relSource + " to " + relTarget, ex);
        }

        PipelineEventBus.emitTool("move_file", relSource + " -> " + relTarget);
        PipelineEventBus.emitFileChanged(relTarget, "MOVED");
        return new MoveResult(relSource, relTarget, "Moved " + relSource + " to " + relTarget);
    }

    @Tool(
            name = "get_git_diff",
            description = "Inspect current Git modifications (status summary and unified diff) inside the workspace."
    )
    public GitDiffResult getGitDiff(
            @ToolParam(required = false, description = "Optional relative file or directory path to scope the diff.")
            String path,
            @ToolParam(required = false, description = "If true, inspect staged changes (--cached); defaults to unstaged changes.")
            Boolean staged) {
        if (!Files.exists(workspaceRoot.resolve(".git"))) {
            PipelineEventBus.emitTool("get_git_diff", "not a git repo");
            return new GitDiffResult(false, "", "Workspace is not a Git repository.", false);
        }

        String scopedRelPath = null;
        if (path != null && !path.isBlank()) {
            Path scoped = resolveSafeReadablePath(path);
            scopedRelPath = toRelativePosix(scoped);
        }

        List<String> statusCmd = new ArrayList<>(List.of("git", "status", "--short"));
        if (scopedRelPath != null) {
            statusCmd.add("--");
            statusCmd.add(scopedRelPath);
        }
        CommandResult statusResult = runGitCommand(statusCmd, null, MAX_COMMAND_OUTPUT_CHARS);

        List<String> diffCmd = new ArrayList<>(List.of("git", "diff"));
        if (Boolean.TRUE.equals(staged)) {
            diffCmd.add("--cached");
        }
        if (scopedRelPath != null) {
            diffCmd.add("--");
            diffCmd.add(scopedRelPath);
        }
        CommandResult diffResult = runGitCommand(diffCmd, null, MAX_DIFF_CHARS + 1);

        boolean truncated = diffResult.output().length() > MAX_DIFF_CHARS;
        String diffText = truncated ? diffResult.output().substring(0, MAX_DIFF_CHARS) : diffResult.output();
        PipelineEventBus.emitTool("get_git_diff", scopedRelPath != null ? scopedRelPath : (Boolean.TRUE.equals(staged) ? "staged" : "working tree"));
        return new GitDiffResult(true, diffText, statusResult.output(), truncated);
    }

    private Set<String> extractAndValidatePatchPaths(String patch) {
        Set<String> touched = new LinkedHashSet<>();
        for (String line : patch.split("\\R")) {
            Matcher gitHeader = DIFF_GIT_HEADER.matcher(line);
            if (gitHeader.matches()) {
                touched.add(validatePatchPath(gitHeader.group(1)));
                touched.add(validatePatchPath(gitHeader.group(2)));
                continue;
            }
            Matcher fileHeader = DIFF_FILE_HEADER.matcher(line);
            if (fileHeader.matches()) {
                String candidate = stripDiffTimestamp(fileHeader.group(1));
                if (!"/dev/null".equals(candidate)) {
                    touched.add(validatePatchPath(candidate));
                }
                continue;
            }
            Matcher rawHeader = DIFF_RAW_HEADER.matcher(line);
            if (rawHeader.matches()) {
                String candidate = stripDiffTimestamp(rawHeader.group(1));
                if (!"/dev/null".equals(candidate)) {
                    touched.add(validatePatchPath(candidate));
                }
            }
        }
        if (touched.isEmpty()) {
            throw new IllegalArgumentException("Patch does not contain any valid unified diff file headers.");
        }
        return touched;
    }

    private String validatePatchPath(String rawPath) {
        String cleaned = rawPath.trim();
        if (cleaned.startsWith("\"") && cleaned.endsWith("\"") && cleaned.length() >= 2) {
            cleaned = cleaned.substring(1, cleaned.length() - 1);
        }
        Path resolved = resolveSafeWritablePath(cleaned);
        return toRelativePosix(resolved);
    }

    private static String stripDiffTimestamp(String value) {
        int tab = value.indexOf('\t');
        return (tab >= 0 ? value.substring(0, tab) : value).trim();
    }

    private Path resolveSafeWritablePath(String path) {
        Path resolved = resolveSafeReadablePath(path);
        String rel = toRelativePosix(resolved);
        if (rel.isEmpty() || rel.equals(".")) {
            throw new IllegalArgumentException("Target path cannot be the workspace root.");
        }
        String lower = rel.toLowerCase(Locale.ROOT);
        if (lower.equals(".git") || lower.startsWith(".git/")) {
            throw new IllegalArgumentException("Modifying .git internals is not allowed: " + path);
        }
        // Check nearest existing ancestor to block symlink escapes for not-yet-created files.
        Path cursor = resolved;
        while (cursor != null && !Files.exists(cursor) && !cursor.equals(workspaceRoot)) {
            cursor = cursor.getParent();
        }
        if (cursor != null && Files.exists(cursor)) {
            ensureRealPathWithinWorkspace(cursor, path);
        }
        return resolved;
    }

    private Path resolveSafeReadablePath(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("File path cannot be empty.");
        }
        String normalized = path.trim().replace('\\', '/');
        if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:.*") || normalized.contains("..")) {
            throw new IllegalArgumentException("Unsafe workspace path: " + path);
        }
        Path candidate = workspaceRoot.resolve(normalized).normalize();
        if (!candidate.startsWith(workspaceRoot)) {
            throw new IllegalArgumentException("Path escapes workspace root: " + path);
        }
        if (Files.exists(candidate)) {
            ensureRealPathWithinWorkspace(candidate, path);
        }
        return candidate;
    }

    private void ensureRealPathWithinWorkspace(Path existingPath, String originalInput) {
        try {
            Path realCandidate = existingPath.toRealPath();
            if (!realCandidate.startsWith(realWorkspaceRoot)) {
                throw new IllegalArgumentException("Path escapes workspace root via symlink: " + originalInput);
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Unable to resolve path: " + originalInput);
        }
    }

    private static void validateWriteSize(int length, String path) {
        if (length > MAX_WRITE_BYTES) {
            throw new IllegalArgumentException(
                    "File content exceeds maximum allowed size of " + MAX_WRITE_BYTES + " bytes: " + path);
        }
    }

    private String toRelativePosix(Path path) {
        return workspaceRoot.relativize(path).toString().replace('\\', '/');
    }

    private CommandResult runGitCommand(List<String> command, byte[] stdinBytes, int maxOutputChars) {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workspaceRoot.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");

        Process process;
        try {
            process = pb.start();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to execute git command.", ex);
        }

        StringBuilder output = new StringBuilder();
        Thread reader = new Thread(() -> readStreamBounded(process.getInputStream(), output, maxOutputChars), "git-tool-output");
        reader.setDaemon(true);
        reader.start();

        if (stdinBytes != null) {
            try (OutputStream out = process.getOutputStream()) {
                out.write(stdinBytes);
                out.flush();
            } catch (IOException ignored) {
                // Process may exit early on invalid patch; error details are captured on stdout/stderr.
            }
        }

        boolean finished;
        try {
            finished = process.waitFor(GIT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Git command was interrupted.", ex);
        }

        if (!finished) {
            process.destroyForcibly();
            joinQuietly(reader);
            throw new IllegalStateException("Git command timed out after " + GIT_TIMEOUT_SECONDS + " seconds.");
        }

        joinQuietly(reader);
        return new CommandResult(process.exitValue(), output.toString().stripTrailing());
    }

    private static void readStreamBounded(InputStream inputStream, StringBuilder target, int maxChars) {
        byte[] buffer = new byte[2048];
        try (InputStream in = inputStream) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (target.length() < maxChars) {
                    String chunk = new String(buffer, 0, read, StandardCharsets.UTF_8);
                    int remaining = maxChars - target.length();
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

    private record CommandResult(int exitCode, String output) {
    }

    public record WriteResult(String path, String action, long bytesWritten, String message) {
    }

    public record PatchResult(boolean applied, List<String> filesTouched, String output) {
    }

    public record MoveResult(String sourcePath, String targetPath, String message) {
    }

    public record GitDiffResult(boolean isGitRepository, String diff, String statusSummary, boolean truncated) {
    }
}
