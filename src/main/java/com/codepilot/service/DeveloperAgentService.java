package com.codepilot.service;

import com.codepilot.exception.InvalidArchitectResponseException;
import com.codepilot.exception.InvalidDeveloperResponseException;
import com.codepilot.model.ArchitectResponse;
import com.codepilot.model.ArchitectStatus;
import com.codepilot.model.DeveloperResponse;
import com.codepilot.model.DeveloperResponse.GeneratedFile;
import com.codepilot.tools.WorkspaceToolFactory;
import com.codepilot.tools.WorkspaceToolFactory.DeveloperWorkspaceTools;
import com.codepilot.validator.ArchitectResponseValidator;
import com.codepilot.validator.DeveloperResponseValidator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Developer AI Agent that turns a validated {@link ArchitectResponse} into source files and tests.
 */
@Service
public class DeveloperAgentService {

    private static final int MAX_VALIDATION_RETRIES = 2;

    private final ChatClient chatClient;
    private final ArchitectResponseValidator architectResponseValidator;
    private final DeveloperResponseValidator developerResponseValidator;
    private final WorkspaceToolFactory workspaceToolFactory;
    private final ObjectMapper objectMapper;

    public DeveloperAgentService(
            ChatClient.Builder chatClientBuilder,
            ArchitectResponseValidator architectResponseValidator,
            DeveloperResponseValidator developerResponseValidator,
            WorkspaceToolFactory workspaceToolFactory,
            ObjectMapper objectMapper,
            @Value("classpath:/prompts/dev-agent.st") Resource devSystemPrompt
    ) {
        this.chatClient = chatClientBuilder
                .defaultSystem(devSystemPrompt)
                .build();
        this.architectResponseValidator = architectResponseValidator;
        this.developerResponseValidator = developerResponseValidator;
        this.workspaceToolFactory = workspaceToolFactory;
        this.objectMapper = objectMapper;
    }

    /**
     * Implements a ready technical architecture blueprint directly inside the required workspace
     * using read-only and write/Git workspace tools, then validates and returns the structured response.
     *
     * @param architectResponse validated output from the Tech Architect Agent
     * @param workspaceId       required workspace ID where implementation takes place
     * @return validated {@link DeveloperResponse} with {@code outputDirectory} set to the workspace path
     */
    public DeveloperResponse implement(ArchitectResponse architectResponse, String workspaceId) {
        return implement(architectResponse, workspaceId, null);
    }

    /**
     * Implements a ready technical architecture blueprint directly inside the required workspace
     * using read-only, write/Git, and verification tools, optionally supplying feedback from a
     * previous failed verification attempt (used by the LangGraph4j retry loop).
     *
     * @param architectResponse    validated output from the Tech Architect Agent
     * @param workspaceId          required workspace ID where implementation takes place
     * @param verificationFeedback optional failure feedback from a previous attempt
     * @return validated {@link DeveloperResponse} with {@code outputDirectory} and {@code verificationReport}
     */
    public DeveloperResponse implement(
            ArchitectResponse architectResponse, String workspaceId, String verificationFeedback) {
        validateInput(architectResponse, workspaceId);

        String trimmedWorkspaceId = workspaceId.trim();
        DeveloperWorkspaceTools tools = workspaceToolFactory.developerToolsForWorkspace(trimmedWorkspaceId);
        String architectureJson = objectMapper.writeValueAsString(architectResponse);

        DeveloperResponse normalized = LlmValidationRetry.execute(
                "Developer Agent",
                MAX_VALIDATION_RETRIES,
                InvalidDeveloperResponseException.class,
                validationFeedback -> normalizeFiles(invokeDeveloperModel(
                        architectureJson, trimmedWorkspaceId, verificationFeedback, validationFeedback, tools)),
                developerResponseValidator::validate,
                InvalidDeveloperResponseException::new);
        return normalized.withOutputDirectoryAndReport(
                tools.workspaceDir().toString(),
                tools.verificationTools().buildReport());
    }

    private DeveloperResponse invokeDeveloperModel(
            String architectureJson,
            String workspaceId,
            String verificationFeedback,
            String validationFeedback,
            DeveloperWorkspaceTools tools) {
        String feedbackBlock = (verificationFeedback != null && !verificationFeedback.isBlank())
                ? "\n\n<previous_verification_failures>\n" + verificationFeedback.trim()
                        + "\n</previous_verification_failures>\n"
                        + "Fix all issues reported above and re-run run_build and run_tests until they succeed."
                : "";
        return chatClient.prompt()
                .tools(tools.readTools(), tools.writeTools(), tools.verificationTools())
                .user(user -> user.text("""
                        Implement the following technical architecture blueprint in workspace "{workspaceId}".
                        1. Use the repository inspection tools (get_repository_structure, search_code,
                           read_file, find_symbol, get_file_dependencies, search_references) to understand
                           the existing codebase.
                        2. Implement the changes using create_file, update_file, delete_file, apply_patch,
                           or move_file.
                        3. Verify compilation and tests using run_build, run_tests, run_specific_test,
                           get_build_logs, get_test_results, and run_static_analysis. Fix any failures
                           and re-verify before completing.
                        4. Inspect your modifications using get_git_diff before returning the structured
                           DeveloperResponse.{feedback}{validationFix}

                        <architecture_blueprint>
                        {architecture}
                        </architecture_blueprint>
                        """)
                        .param("workspaceId", workspaceId)
                        .param("feedback", feedbackBlock)
                        .param("validationFix", LlmValidationRetry.formatFeedbackBlock(validationFeedback))
                        .param("architecture", architectureJson))
                .call()
                .entity(DeveloperResponse.class);
    }

    private DeveloperResponse normalizeFiles(DeveloperResponse response) {
        if (response == null) {
            return null;
        }
        List<GeneratedFile> dedupedTests = deduplicateList(response.testFiles());
        Map<String, GeneratedFile> testByPath = new LinkedHashMap<>();
        if (dedupedTests != null) {
            for (GeneratedFile file : dedupedTests) {
                String key = normalizePathKey(file != null ? file.path() : null);
                if (key != null) {
                    testByPath.putIfAbsent(key, file);
                }
            }
        }

        List<GeneratedFile> dedupedFiles = deduplicateList(response.files());
        if (dedupedFiles != null) {
            List<GeneratedFile> sourceFiles = new ArrayList<>();
            List<GeneratedFile> movedOrExistingTests = dedupedTests != null ? new ArrayList<>(dedupedTests) : new ArrayList<>();
            for (GeneratedFile file : dedupedFiles) {
                String key = normalizePathKey(file != null ? file.path() : null);
                GeneratedFile matchingTest = key != null ? testByPath.get(key) : null;
                boolean sameContent = matchingTest != null && matchingTest.content() != null
                        && matchingTest.content().equals(file.content());
                boolean isTestPath = isTestFilePath(key);
                if (matchingTest != null && (sameContent || isTestPath)) {
                    continue;
                }
                if (matchingTest == null && isTestPath) {
                    testByPath.put(key, file);
                    movedOrExistingTests.add(file);
                    continue;
                }
                sourceFiles.add(file);
            }
            dedupedFiles = sourceFiles;
            dedupedTests = movedOrExistingTests;
        }

        return new DeveloperResponse(
                response.status(),
                response.featureName(),
                response.summary(),
                response.outputDirectory(),
                dedupedFiles,
                dedupedTests,
                response.buildAndRunInstructions(),
                response.implementedRequirements(),
                response.assumptions(),
                response.blockerReasons(),
                response.verificationReport()
        );
    }

    private static boolean isTestFilePath(String normalizedLowerPath) {
        if (normalizedLowerPath == null) {
            return false;
        }
        return normalizedLowerPath.contains("/test/")
                || normalizedLowerPath.startsWith("test/")
                || normalizedLowerPath.matches(".*(test|tests|spec)\\.[^./]+$");
    }

    private static List<GeneratedFile> deduplicateList(List<GeneratedFile> files) {
        if (files == null) {
            return null;
        }
        Map<String, GeneratedFile> unique = new LinkedHashMap<>();
        List<GeneratedFile> result = new ArrayList<>();
        for (GeneratedFile file : files) {
            if (file == null) {
                result.add(null);
                continue;
            }
            String key = normalizePathKey(file.path());
            if (key == null) {
                result.add(file);
                continue;
            }
            GeneratedFile existing = unique.get(key);
            if (existing == null) {
                unique.put(key, file);
                result.add(file);
            } else if (existing.content() == null || !existing.content().equals(file.content())) {
                // Keep conflicting duplicates so DeveloperResponseValidator surfaces the conflict.
                result.add(file);
            }
        }
        return result;
    }

    private static String normalizePathKey(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        return path.trim().replace('\\', '/').toLowerCase(Locale.ROOT);
    }

    private void validateInput(ArchitectResponse architectResponse, String workspaceId) {
        if (architectResponse == null) {
            throw new IllegalArgumentException("Architecture blueprint cannot be null.");
        }
        try {
            architectResponseValidator.validate(architectResponse);
        } catch (InvalidArchitectResponseException ex) {
            throw new IllegalArgumentException("Invalid architecture blueprint: " + ex.getMessage());
        }
        if (architectResponse.status() != ArchitectStatus.READY) {
            throw new IllegalArgumentException(
                    "Cannot implement while architecture status is " + architectResponse.status() + ".");
        }
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new IllegalArgumentException("Workspace ID cannot be empty.");
        }
    }
}
