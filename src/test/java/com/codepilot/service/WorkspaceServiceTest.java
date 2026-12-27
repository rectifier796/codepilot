package com.codepilot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codepilot.exception.GitCloneException;
import com.codepilot.exception.WorkspaceAlreadyExistsException;
import com.codepilot.exception.WorkspaceNotFoundException;
import com.codepilot.model.WorkspaceResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkspaceServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void createsBlankWorkspaceWhenGitUrlIsMissing() {
        Path rootDir = tempDir.resolve("workspace-root");
        WorkspaceService service = new WorkspaceService(rootDir);

        WorkspaceResponse response = service.create("my-app", null);

        Path expectedPath = rootDir.resolve("my-app").toAbsolutePath().normalize();
        assertThat(response.name()).isEqualTo("my-app");
        assertThat(response.path()).isEqualTo(expectedPath.toString());
        assertThat(response.gitUrl()).isNull();
        assertThat(response.cloned()).isFalse();
        assertThat(Files.isDirectory(expectedPath)).isTrue();
    }

    @Test
    void createsBlankWorkspaceWhenGitUrlIsBlank() {
        WorkspaceService service = new WorkspaceService(tempDir);

        WorkspaceResponse response = service.create("blank_ws.1", "   ");

        assertThat(response.cloned()).isFalse();
        assertThat(response.gitUrl()).isNull();
        assertThat(Files.isDirectory(tempDir.resolve("blank_ws.1"))).isTrue();
    }

    @Test
    void clonesRepositoryIntoWorkspaceDirectoryWhenGitUrlPresent() {
        AtomicReference<String> capturedUrl = new AtomicReference<>();
        AtomicReference<Path> capturedTarget = new AtomicReference<>();

        WorkspaceService service = new WorkspaceService(tempDir, (url, target) -> {
            capturedUrl.set(url);
            capturedTarget.set(target);
            try {
                Files.createDirectories(target);
                Files.writeString(target.resolve("README.md"), "# Demo");
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });

        WorkspaceResponse response = service.create("demo-repo", "  https://github.com/org/demo-repo.git  ");

        Path expectedPath = tempDir.resolve("demo-repo").toAbsolutePath().normalize();
        assertThat(capturedUrl.get()).isEqualTo("https://github.com/org/demo-repo.git");
        assertThat(capturedTarget.get()).isEqualTo(expectedPath);
        assertThat(response.name()).isEqualTo("demo-repo");
        assertThat(response.path()).isEqualTo(expectedPath.toString());
        assertThat(response.gitUrl()).isEqualTo("https://github.com/org/demo-repo.git");
        assertThat(response.cloned()).isTrue();
        assertThat(expectedPath.resolve("README.md")).exists();
    }

    @Test
    void acceptsScpStyleSshGitUrl() {
        AtomicReference<String> capturedUrl = new AtomicReference<>();
        WorkspaceService service = new WorkspaceService(tempDir, (url, target) -> {
            capturedUrl.set(url);
            try {
                Files.createDirectories(target);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });

        WorkspaceResponse response = service.create("ssh-repo", "git@github.com:org/demo-repo.git");

        assertThat(capturedUrl.get()).isEqualTo("git@github.com:org/demo-repo.git");
        assertThat(response.cloned()).isTrue();
    }

    @Test
    void cleansUpPartialDirectoryWhenGitCloneFails() {
        WorkspaceService service = new WorkspaceService(tempDir, (url, target) -> {
            try {
                Files.createDirectories(target);
                Files.writeString(target.resolve("partial.txt"), "incomplete");
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
            throw new GitCloneException("Git clone failed with exit code 128.");
        });

        assertThatThrownBy(() -> service.create("broken-repo", "https://github.com/org/missing.git"))
                .isInstanceOf(GitCloneException.class)
                .hasMessageContaining("exit code 128");

        assertThat(tempDir.resolve("broken-repo")).doesNotExist();
    }

    @Test
    void throwsWhenWorkspaceAlreadyExists() throws Exception {
        Files.createDirectories(tempDir.resolve("existing"));
        WorkspaceService service = new WorkspaceService(tempDir);

        assertThatThrownBy(() -> service.create("existing", null))
                .isInstanceOf(WorkspaceAlreadyExistsException.class)
                .hasMessageContaining("existing");
    }

    @Test
    void resolvesExistingWorkspaceAndRejectsMissingOrInvalidId() throws Exception {
        Path existing = Files.createDirectories(tempDir.resolve("acme-app"));
        WorkspaceService service = new WorkspaceService(tempDir);

        assertThat(service.resolveWorkspace("acme-app")).isEqualTo(existing.toRealPath());
        assertThatThrownBy(() -> service.resolveWorkspace("missing-app"))
                .isInstanceOf(WorkspaceNotFoundException.class)
                .hasMessageContaining("missing-app");
        assertThatThrownBy(() -> service.resolveWorkspace("ACME-APP"))
                .isInstanceOf(WorkspaceNotFoundException.class)
                .hasMessageContaining("ACME-APP");
        assertThatThrownBy(() -> service.resolveWorkspace("acme-app."))
                .isInstanceOf(WorkspaceNotFoundException.class)
                .hasMessageContaining("acme-app.");
        assertThatThrownBy(() -> service.resolveWorkspace("../evil"))
                .isInstanceOf(IllegalArgumentException.class);

        WorkspaceService missingRootService = new WorkspaceService(tempDir.resolve("does-not-exist"));
        assertThatThrownBy(() -> missingRootService.resolveWorkspace("acme-app"))
                .isInstanceOf(WorkspaceNotFoundException.class);
    }

    @Test
    void listsWorkspacesSortedAndMarksGitRepositories() throws Exception {
        Files.createDirectories(tempDir.resolve("zeta-app"));
        Path alpha = Files.createDirectories(tempDir.resolve("alpha-repo"));
        Files.createDirectories(alpha.resolve(".git"));
        Files.writeString(tempDir.resolve("ignore-file.txt"), "not a workspace");

        WorkspaceService service = new WorkspaceService(tempDir);
        assertThat(service.listWorkspaces())
                .extracting(WorkspaceResponse::name, WorkspaceResponse::cloned)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("alpha-repo", true),
                        org.assertj.core.groups.Tuple.tuple("zeta-app", false));

        WorkspaceService missingRoot = new WorkspaceService(tempDir.resolve("missing-root"));
        assertThat(missingRoot.listWorkspaces()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "..", ".", "../evil", "a/b", "a\\b", "-flag", "has space"})
    void rejectsUnsafeOrInvalidWorkspaceNames(String invalidName) {
        WorkspaceService service = new WorkspaceService(tempDir);

        assertThatThrownBy(() -> service.create(invalidName, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "--upload-pack=evil",
            "file:///etc/passwd",
            "ext::sh -c id",
            "ftp://example.com/repo.git",
            "https://github.com/org/repo with spaces.git",
            "not-a-url"
    })
    void rejectsUnsafeOrUnsupportedGitUrls(String invalidUrl) {
        WorkspaceService service = new WorkspaceService(tempDir, (url, target) -> {
            throw new AssertionError("Should not invoke git clone for invalid URL: " + url);
        });

        assertThatThrownBy(() -> service.create("valid-name", invalidUrl))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(tempDir.resolve("valid-name")).doesNotExist();
    }

    @Test
    void registersAndResolvesLocalDirectoryDeterministically() throws Exception {
        Path externalDir = Files.createTempDirectory("codepilot-ext-project");
        try {
            Files.createDirectories(externalDir.resolve(".git"));
            WorkspaceService service = new WorkspaceService(tempDir);

            WorkspaceResponse first = service.registerLocalDirectory(externalDir.toString());
            WorkspaceResponse second = service.registerLocalDirectory(externalDir.toString());

            assertThat(first.name()).startsWith("local-").isEqualTo(second.name());
            assertThat(first.cloned()).isTrue();
            assertThat(service.resolveWorkspace(first.name())).isEqualTo(externalDir.toRealPath());
        } finally {
            Files.deleteIfExists(externalDir.resolve(".git"));
            Files.deleteIfExists(externalDir);
        }
    }

    @Test
    void rejectsMissingOrRootLocalDirectory() {
        WorkspaceService service = new WorkspaceService(tempDir);
        Path missing = tempDir.resolve("does-not-exist");

        assertThatThrownBy(() -> service.registerLocalDirectory(missing.toString()))
                .isInstanceOf(com.codepilot.exception.WorkspaceNotFoundException.class);

        Path root = tempDir.toAbsolutePath().getRoot();
        assertThatThrownBy(() -> service.registerLocalDirectory(root.toString()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("filesystem root");
    }
}
