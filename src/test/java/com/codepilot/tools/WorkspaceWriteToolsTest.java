package com.codepilot.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codepilot.tools.WorkspaceWriteTools.GitDiffResult;
import com.codepilot.tools.WorkspaceWriteTools.MoveResult;
import com.codepilot.tools.WorkspaceWriteTools.PatchResult;
import com.codepilot.tools.WorkspaceWriteTools.WriteResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

class WorkspaceWriteToolsTest {

        @TempDir
        Path tempDir;

        private WorkspaceWriteTools writeTools;

        @BeforeEach
        void setUp() {
                writeTools = new WorkspaceWriteTools(tempDir);
        }

        @Test
        void registersSixWriteToolsAndStrictlySeparatesThemFromReadOnlyTools() {
                List<String> writeNames = toolNames(writeTools);
                assertThat(writeNames).containsExactlyInAnyOrder(
                                "create_file",
                                "update_file",
                                "delete_file",
                                "apply_patch",
                                "move_file",
                                "get_git_diff");

                List<String> readNames = toolNames(new WorkspaceRepositoryTools(tempDir));
                assertThat(readNames).doesNotContainAnyElementsOf(writeNames);
        }

        @Test
        void createUpdateMoveAndDeleteFileLifecycle() throws IOException {
                WriteResult created = writeTools.createFile("src/main/java/Hello.java", "class Hello {}\n");
                assertThat(created.action()).isEqualTo("CREATED");
                assertThat(Files.readString(tempDir.resolve("src/main/java/Hello.java"))).isEqualTo("class Hello {}\n");

                assertThatThrownBy(() -> writeTools.createFile("src/main/java/Hello.java", "dup"))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining("already exists");

                WriteResult updated = writeTools.updateFile("src/main/java/Hello.java", "class Hello { int x = 1; }\n");
                assertThat(updated.action()).isEqualTo("UPDATED");
                assertThat(Files.readString(tempDir.resolve("src/main/java/Hello.java")))
                                .isEqualTo("class Hello { int x = 1; }\n");

                MoveResult moved = writeTools.moveFile("src/main/java/Hello.java", "src/main/java/pkg/Greeting.java");
                assertThat(moved.sourcePath()).isEqualTo("src/main/java/Hello.java");
                assertThat(moved.targetPath()).isEqualTo("src/main/java/pkg/Greeting.java");
                assertThat(tempDir.resolve("src/main/java/Hello.java")).doesNotExist();
                assertThat(tempDir.resolve("src/main/java/pkg/Greeting.java")).exists();

                WriteResult deleted = writeTools.deleteFile("src/main/java/pkg/Greeting.java");
                assertThat(deleted.action()).isEqualTo("DELETED");
                assertThat(tempDir.resolve("src/main/java/pkg/Greeting.java")).doesNotExist();
        }

        @Test
        void updateDeleteAndMoveValidatePreconditions() throws IOException {
                assertThatThrownBy(() -> writeTools.updateFile("missing.txt", "data"))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining("does not exist");

                assertThatThrownBy(() -> writeTools.deleteFile("missing.txt"))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining("does not exist");

                Files.createDirectories(tempDir.resolve("subdir"));
                assertThatThrownBy(() -> writeTools.deleteFile("subdir"))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining("regular file");

                writeTools.createFile("a.txt", "A");
                writeTools.createFile("b.txt", "B");
                assertThatThrownBy(() -> writeTools.moveFile("a.txt", "b.txt"))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining("already exists");
        }

        @Test
        void appliesUnifiedDiffPatchAndRejectsUnsafeOrInvalidPatches() throws Exception {
                initGitRepo(tempDir);
                writeTools.createFile("app.txt", "line1\nline2\nline3\n");
                runGit(tempDir, "add", "app.txt");
                runGit(tempDir, "commit", "-m", "initial");

                String validPatch = """
                                diff --git a/app.txt b/app.txt
                                --- a/app.txt
                                +++ b/app.txt
                                @@ -1,3 +1,3 @@
                                 line1
                                -line2
                                +line2-updated
                                 line3
                                """;

                PatchResult result = writeTools.applyPatch(validPatch);
                assertThat(result.applied()).isTrue();
                assertThat(result.filesTouched()).containsExactly("app.txt");
                assertThat(Files.readString(tempDir.resolve("app.txt")))
                                .isEqualToNormalizingNewlines("line1\nline2-updated\nline3\n");

                String traversalPatch = """
                                diff --git a/../escape.txt b/../escape.txt
                                --- a/../escape.txt
                                +++ b/../escape.txt
                                @@ -1 +1 @@
                                -old
                                +new
                                """;
                assertThatThrownBy(() -> writeTools.applyPatch(traversalPatch))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining("Unsafe");

                String gitInternalPatch = """
                                diff --git a/.git/config b/.git/config
                                --- a/.git/config
                                +++ b/.git/config
                                @@ -1 +1 @@
                                -old
                                +new
                                """;
                assertThatThrownBy(() -> writeTools.applyPatch(gitInternalPatch))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining(".git");

                String badContextPatch = """
                                diff --git a/app.txt b/app.txt
                                --- a/app.txt
                                +++ b/app.txt
                                @@ -1,3 +1,3 @@
                                 line1
                                -DOES_NOT_EXIST
                                +nope
                                 line3
                                """;
                assertThatThrownBy(() -> writeTools.applyPatch(badContextPatch))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining("failed validation");
                assertThat(Files.readString(tempDir.resolve("app.txt")))
                                .isEqualToNormalizingNewlines("line1\nline2-updated\nline3\n");
        }

        @Test
        void getGitDiffHandlesNonGitWorkspaceAndRealRepositoryChanges() throws Exception {
                GitDiffResult nonGit = writeTools.getGitDiff(null, false);
                assertThat(nonGit.isGitRepository()).isFalse();
                assertThat(nonGit.statusSummary()).contains("not a Git repository");

                initGitRepo(tempDir);
                writeTools.createFile("calc.java", "class Calc { int add(int a, int b) { return a + b; } }\n");
                runGit(tempDir, "add", "calc.java");
                runGit(tempDir, "commit", "-m", "initial");

                writeTools.updateFile("calc.java", "class Calc { long add(long a, long b) { return a + b; } }\n");
                writeTools.createFile("notes.txt", "new untracked file\n");

                GitDiffResult unstaged = writeTools.getGitDiff(null, false);
                assertThat(unstaged.isGitRepository()).isTrue();
                assertThat(unstaged.diff()).contains("-class Calc { int add").contains("+class Calc { long add");
                assertThat(unstaged.statusSummary()).contains("M calc.java").contains("?? notes.txt");

                runGit(tempDir, "add", "calc.java");
                GitDiffResult staged = writeTools.getGitDiff("calc.java", true);
                assertThat(staged.isGitRepository()).isTrue();
                assertThat(staged.diff()).contains("+class Calc { long add");
        }

        @Test
        void blocksPathTraversalAndGitInternalWrites() {
                assertThatThrownBy(() -> writeTools.createFile("../outside.txt", "bad"))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining("Unsafe");
                assertThatThrownBy(() -> writeTools.createFile(".git/hooks/pre-commit", "bad"))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining(".git");
                assertThatThrownBy(() -> writeTools.updateFile(".git/config", "bad"))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining(".git");
                assertThatThrownBy(() -> writeTools.deleteFile(".git/HEAD"))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining(".git");
                assertThatThrownBy(() -> writeTools.moveFile("a.txt", "../b.txt"))
                                .isInstanceOf(IllegalArgumentException.class)
                                .hasMessageContaining("Unsafe");
        }

        private static List<String> toolNames(Object toolObject) {
                ToolCallback[] callbacks = MethodToolCallbackProvider.builder()
                                .toolObjects(toolObject)
                                .build()
                                .getToolCallbacks();
                return Arrays.stream(callbacks)
                                .map(cb -> cb.getToolDefinition().name())
                                .toList();
        }

        private static void initGitRepo(Path dir) throws Exception {
                runGit(dir, "init");
                runGit(dir, "config", "user.email", "test@codepilot.local");
                runGit(dir, "config", "user.name", "CodePilot Test");
        }

        private static void runGit(Path dir, String... args) throws Exception {
                List<String> cmd = new java.util.ArrayList<>();
                cmd.add("git");
                cmd.addAll(List.of(args));
                Process process = new ProcessBuilder(cmd)
                                .directory(dir.toFile())
                                .redirectErrorStream(true)
                                .start();
                String out = new String(process.getInputStream().readAllBytes());
                int exit = process.waitFor();
                if (exit != 0) {
                        throw new AssertionError(
                                        "git command failed (" + exit + "): " + String.join(" ", args) + "\n" + out);
                }
        }
}
