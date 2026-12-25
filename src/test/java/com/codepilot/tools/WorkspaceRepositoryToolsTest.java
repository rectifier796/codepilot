package com.codepilot.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codepilot.tools.WorkspaceRepositoryTools.CodeSearchResult;
import com.codepilot.tools.WorkspaceRepositoryTools.FileContent;
import com.codepilot.tools.WorkspaceRepositoryTools.FileDependencies;
import com.codepilot.tools.WorkspaceRepositoryTools.ReferenceSearchResult;
import com.codepilot.tools.WorkspaceRepositoryTools.RepositoryStructure;
import com.codepilot.tools.WorkspaceRepositoryTools.SymbolSearchResult;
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

class WorkspaceRepositoryToolsTest {

    @TempDir
    Path tempDir;

    private WorkspaceRepositoryTools tools;

    @BeforeEach
    void setUp() throws IOException {
        write("src/main/java/com/acme/model/User.java", """
                package com.acme.model;

                public record User(String id, String email) {
                }
                """);
        write("src/main/java/com/acme/service/AuthService.java", """
                package com.acme.service;

                import com.acme.model.User;
                import java.util.Optional;

                public class AuthService {
                    private final TokenStore tokenStore;

                    public AuthService(TokenStore tokenStore) {
                        this.tokenStore = tokenStore;
                    }

                    public Optional<User> authenticate(String email) {
                        return tokenStore.findByEmail(email);
                    }
                }
                """);
        write("src/main/java/com/acme/service/TokenStore.java", """
                package com.acme.service;

                import com.acme.model.User;
                import java.util.Optional;

                public interface TokenStore {
                    Optional<User> findByEmail(String email);
                }
                """);
        write("src/main/java/com/acme/controller/AuthController.java", """
                package com.acme.controller;

                import com.acme.service.AuthService;

                public class AuthController {
                    private final AuthService authService;

                    public AuthController(AuthService authService) {
                        this.authService = authService;
                    }

                    public void login(String email) {
                        authService.authenticate(email);
                    }
                }
                """);
        write("frontend/src/api.ts", """
                import { getBaseUrl } from './config';
                import axios from 'axios';

                export const loginUser = async (email: string) => {
                    return axios.post(`${getBaseUrl()}/login`, { email });
                };
                """);
        write("frontend/src/config.ts", """
                export function getBaseUrl(): string {
                    return 'https://example.com';
                }
                """);
        // Ignored directories and binary file
        write(".git/HEAD", "ref: refs/heads/main");
        write("node_modules/pkg/index.js", "module.exports = {};");
        write("target/classes/Ignored.java", "class Ignored {}");
        Path binFile = tempDir.resolve("assets/logo.png");
        Files.createDirectories(binFile.getParent());
        Files.write(binFile, new byte[]{0, 1, 2, 3});

        tools = new WorkspaceRepositoryTools(tempDir);
    }

    @Test
    void registersAllSixExpectedSpringAiToolNames() {
        ToolCallback[] callbacks = MethodToolCallbackProvider.builder()
                .toolObjects(tools)
                .build()
                .getToolCallbacks();

        List<String> names = Arrays.stream(callbacks)
                .map(cb -> cb.getToolDefinition().name())
                .toList();

        assertThat(names).containsExactlyInAnyOrder(
                "get_repository_structure",
                "search_code",
                "read_file",
                "find_symbol",
                "get_file_dependencies",
                "search_references"
        );
    }

    @Test
    void getRepositoryStructureListsFilesAndIgnoresNoiseDirectories() {
        RepositoryStructure structure = tools.getRepositoryStructure(null, 10);

        assertThat(structure.root()).isEqualTo(".");
        assertThat(structure.truncated()).isFalse();
        assertThat(structure.entries()).contains(
                "src/",
                "src/main/java/com/acme/service/AuthService.java",
                "frontend/src/api.ts"
        );
        assertThat(structure.entries())
                .noneMatch(e -> e.startsWith(".git") || e.startsWith("node_modules") || e.startsWith("target"));
    }

    @Test
    void getRepositoryStructureRespectsSubPathAndEmptyWorkspace() throws IOException {
        RepositoryStructure frontend = tools.getRepositoryStructure("frontend", 5);
        assertThat(frontend.root()).isEqualTo("frontend");
        assertThat(frontend.entries()).contains("frontend/src/api.ts", "frontend/src/config.ts");
        assertThat(frontend.entries()).noneMatch(e -> e.startsWith("src/"));

        Path emptyDir = Files.createDirectories(tempDir.resolve("empty-ws"));
        RepositoryStructure empty = new WorkspaceRepositoryTools(emptyDir).getRepositoryStructure(null, null);
        assertThat(empty.entries()).isEmpty();
    }

    @Test
    void searchCodeRanksExactAndMultiTermMatches() {
        CodeSearchResult exact = tools.searchCode("findByEmail", null, 10);
        assertThat(exact.matches()).isNotEmpty();
        assertThat(exact.matches())
                .extracting(m -> m.path())
                .contains("src/main/java/com/acme/service/AuthService.java", "src/main/java/com/acme/service/TokenStore.java");

        CodeSearchResult semantic = tools.searchCode("auth login email", "src", 10);
        assertThat(semantic.matches()).isNotEmpty();
        assertThat(semantic.matches().get(0).path()).contains("Auth");
    }

    @Test
    void readFileReturnsFullContentAndBlocksUnsafeOrBinaryFiles() {
        FileContent content = tools.readFile("src/main/java/com/acme/model/User.java");
        assertThat(content.path()).isEqualTo("src/main/java/com/acme/model/User.java");
        assertThat(content.content()).contains("public record User(String id, String email)");
        assertThat(content.truncated()).isFalse();
        assertThat(content.lineCount()).isGreaterThanOrEqualTo(4);

        assertThatThrownBy(() -> tools.readFile("../../etc/passwd"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsafe");

        assertThatThrownBy(() -> tools.readFile("assets/logo.png"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("binary");
    }

    @Test
    void findSymbolLocatesClassesInterfacesMethodsAndFunctions() {
        SymbolSearchResult cls = tools.findSymbol("AuthService", "class", 10);
        assertThat(cls.matches()).hasSize(1);
        assertThat(cls.matches().get(0).path()).isEqualTo("src/main/java/com/acme/service/AuthService.java");
        assertThat(cls.matches().get(0).kind()).isEqualTo("class");

        SymbolSearchResult iface = tools.findSymbol("TokenStore", "interface", 10);
        assertThat(iface.matches()).hasSize(1);
        assertThat(iface.matches().get(0).kind()).isEqualTo("interface");

        SymbolSearchResult method = tools.findSymbol("authenticate", "method", 10);
        assertThat(method.matches()).hasSize(1);
        assertThat(method.matches().get(0).path()).isEqualTo("src/main/java/com/acme/service/AuthService.java");

        SymbolSearchResult tsFunc = tools.findSymbol("loginUser", "function", 10);
        assertThat(tsFunc.matches()).hasSize(1);
        assertThat(tsFunc.matches().get(0).path()).isEqualTo("frontend/src/api.ts");
    }

    @Test
    void getFileDependenciesResolvesInternalExternalAndDependentsForJavaAndTypeScript() {
        FileDependencies javaDeps = tools.getFileDependencies("src/main/java/com/acme/service/AuthService.java");
        assertThat(javaDeps.internalDependencies()).containsExactly("src/main/java/com/acme/model/User.java");
        assertThat(javaDeps.externalDependencies()).containsExactly("java.util.Optional");
        assertThat(javaDeps.dependents()).containsExactly("src/main/java/com/acme/controller/AuthController.java");

        FileDependencies tsDeps = tools.getFileDependencies("frontend/src/api.ts");
        assertThat(tsDeps.internalDependencies()).containsExactly("frontend/src/config.ts");
        assertThat(tsDeps.externalDependencies()).containsExactly("axios");

        FileDependencies configDeps = tools.getFileDependencies("frontend/src/config.ts");
        assertThat(configDeps.dependents()).containsExactly("frontend/src/api.ts");
    }

    @Test
    void searchReferencesFindsDeclarationsAndUsages() {
        ReferenceSearchResult refs = tools.searchReferences("AuthService", null, 20);
        assertThat(refs.totalFound()).isGreaterThanOrEqualTo(4);
        assertThat(refs.references())
                .anyMatch(r -> r.path().endsWith("AuthService.java") && r.isDeclaration())
                .anyMatch(r -> r.path().endsWith("AuthController.java") && !r.isDeclaration());
    }

    @Test
    void rejectsPathTraversalAcrossTools() {
        assertThatThrownBy(() -> tools.getRepositoryStructure("../outside", 2))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.searchCode("test", "../outside", 5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.getFileDependencies("../outside.txt"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.searchReferences("User", "../outside", 5))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void write(String relativePath, String content) throws IOException {
        Path file = tempDir.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }
}
