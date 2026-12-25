package com.codepilot.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.codepilot.model.DeveloperResponse.VerificationReport;
import com.codepilot.tools.WorkspaceVerificationTools.BuildLogsResult;
import com.codepilot.tools.WorkspaceVerificationTools.BuildResult;
import com.codepilot.tools.WorkspaceVerificationTools.CommandResult;
import com.codepilot.tools.WorkspaceVerificationTools.StaticAnalysisResult;
import com.codepilot.tools.WorkspaceVerificationTools.TestExecutionResult;
import com.codepilot.tools.WorkspaceVerificationTools.TestReportsResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

class WorkspaceVerificationToolsTest {

    @TempDir
    Path tempDir;

    @Test
    void registersSixVerificationToolsIsolatedFromReadAndWriteTools() {
        WorkspaceVerificationTools verificationTools = new WorkspaceVerificationTools(tempDir);
        List<String> verifyNames = toolNames(verificationTools);

        assertThat(verifyNames).containsExactlyInAnyOrder(
                "run_build",
                "run_tests",
                "run_specific_test",
                "get_build_logs",
                "get_test_results",
                "run_static_analysis"
        );
        assertThat(toolNames(new WorkspaceRepositoryTools(tempDir))).doesNotContainAnyElementsOf(verifyNames);
        assertThat(toolNames(new WorkspaceWriteTools(tempDir))).doesNotContainAnyElementsOf(verifyNames);
    }

    @Test
    void runBuildAndGetBuildLogsCaptureCompilationErrors() throws IOException {
        Files.writeString(tempDir.resolve("pom.xml"), "<project></project>");
        List<List<String>> capturedCommands = new ArrayList<>();

        WorkspaceVerificationTools tools = new WorkspaceVerificationTools(tempDir, (dir, cmd, timeout) -> {
            capturedCommands.add(cmd);
            return new CommandResult(1, """
                    [INFO] Compiling 3 source files
                    [ERROR] COMPILATION ERROR :
                    [ERROR] /src/AddService.java:[12,5] cannot find symbol: method foo()
                    [ERROR] Failed to execute goal maven-compiler-plugin:compile
                    """);
        });

        assertThat(tools.getBuildLogs(false).hasBuildRun()).isFalse();

        BuildResult result = tools.runBuild(true);
        assertThat(result.buildTool()).isEqualTo("MAVEN");
        assertThat(result.success()).isFalse();
        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.errors()).anyMatch(e -> e.contains("cannot find symbol"));
        assertThat(capturedCommands.get(0)).contains("compile", "test-compile", "-B");

        BuildLogsResult errorsOnly = tools.getBuildLogs(true);
        assertThat(errorsOnly.hasBuildRun()).isTrue();
        assertThat(errorsOnly.errors()).isNotEmpty();
        assertThat(errorsOnly.fullLog()).isEmpty();

        BuildLogsResult fullLogs = tools.getBuildLogs(false);
        assertThat(fullLogs.fullLog()).contains("Compiling 3 source files");
    }

    @Test
    void runTestsAndSpecificTestSupportMavenAndGradleAndParseXmlReports() throws IOException {
        Files.writeString(tempDir.resolve("pom.xml"), "<project></project>");
        Path reportsDir = Files.createDirectories(tempDir.resolve("target/surefire-reports"));
        Files.writeString(reportsDir.resolve("TEST-com.acme.AddServiceTest.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <testsuite name="com.acme.AddServiceTest" tests="3" failures="1" errors="0" skipped="1">
                  <testcase classname="com.acme.AddServiceTest" name="addsPositiveNumbers"/>
                  <testcase classname="com.acme.AddServiceTest" name="rejectsOverflow">
                    <failure message="Expected exception but got -1">AssertionError</failure>
                  </testcase>
                  <testcase classname="com.acme.AddServiceTest" name="skippedCase"/>
                </testsuite>
                """);

        List<List<String>> capturedCommands = new ArrayList<>();
        WorkspaceVerificationTools tools = new WorkspaceVerificationTools(tempDir, (dir, cmd, timeout) -> {
            capturedCommands.add(cmd);
            return new CommandResult(1, "Tests run: 3, Failures: 1, Errors: 0, Skipped: 1");
        });

        TestExecutionResult allTests = tools.runTests();
        assertThat(allTests.buildTool()).isEqualTo("MAVEN");
        assertThat(allTests.success()).isFalse();
        assertThat(allTests.summary()).contains("Total: 3", "Passed: 1", "Failures: 1", "Skipped: 1");
        assertThat(allTests.failedTests()).containsExactly("com.acme.AddServiceTest#rejectsOverflow");

        TestExecutionResult specific = tools.runSpecificTest("com.acme.AddServiceTest#rejectsOverflow");
        assertThat(capturedCommands.get(1)).contains("-Dtest=com.acme.AddServiceTest#rejectsOverflow", "-DfailIfNoTests=true");

        TestReportsResult parsed = tools.getTestResults();
        assertThat(parsed.hasReports()).isTrue();
        assertThat(parsed.totalTests()).isEqualTo(3);
        assertThat(parsed.passed()).isEqualTo(1);
        assertThat(parsed.failures()).isEqualTo(1);
        assertThat(parsed.skipped()).isEqualTo(1);
        assertThat(parsed.failedTestDetails()).hasSize(1);
        assertThat(parsed.failedTestDetails().get(0).message()).isEqualTo("Expected exception but got -1");

        // Verify Gradle detection and selector conversion
        Path gradleDir = Files.createDirectories(tempDir.resolve("gradle-app"));
        Files.writeString(gradleDir.resolve("build.gradle"), "plugins { id 'java' }");
        List<List<String>> gradleCmds = new ArrayList<>();
        WorkspaceVerificationTools gradleTools = new WorkspaceVerificationTools(gradleDir, (dir, cmd, timeout) -> {
            gradleCmds.add(cmd);
            return new CommandResult(0, "BUILD SUCCESSFUL");
        });
        TestExecutionResult gradleTest = gradleTools.runSpecificTest("com.acme.AddTest#adds");
        assertThat(gradleTest.buildTool()).isEqualTo("GRADLE");
        assertThat(gradleTest.success()).isTrue();
        assertThat(gradleCmds.get(0)).contains("--tests", "com.acme.AddTest.adds", "--no-daemon");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "-Dbad=true", "AddTest;rm -rf /", "../EvilTest", "has space"})
    void rejectsInvalidTestSelectors(String selector) {
        WorkspaceVerificationTools tools = new WorkspaceVerificationTools(tempDir, (dir, cmd, timeout) -> {
            throw new AssertionError("Should not execute invalid selector");
        });

        assertThatThrownBy(() -> tools.runSpecificTest(selector))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void runStaticAnalysisDetectsConfiguredPluginsAndHandlesUnconfiguredProjects() throws IOException {
        Files.writeString(tempDir.resolve("pom.xml"), "<project></project>");
        WorkspaceVerificationTools noPlugins = new WorkspaceVerificationTools(tempDir, (dir, cmd, timeout) -> {
            throw new AssertionError("Should not run unconfigured plugin");
        });

        StaticAnalysisResult skipped = noPlugins.runStaticAnalysis("auto");
        assertThat(skipped.configured()).isFalse();
        assertThat(skipped.success()).isTrue();
        assertThat(skipped.summary()).contains("No static analysis plugins");

        Files.writeString(tempDir.resolve("pom.xml"), """
                <project>
                  <build>
                    <plugins>
                      <plugin><artifactId>maven-checkstyle-plugin</artifactId></plugin>
                    </plugins>
                  </build>
                </project>
                """);
        List<List<String>> captured = new ArrayList<>();
        WorkspaceVerificationTools withCheckstyle = new WorkspaceVerificationTools(tempDir, (dir, cmd, timeout) -> {
            captured.add(cmd);
            return new CommandResult(0, "Checkstyle passed");
        });

        StaticAnalysisResult analysis = withCheckstyle.runStaticAnalysis("auto");
        assertThat(analysis.configured()).isTrue();
        assertThat(analysis.success()).isTrue();
        assertThat(captured.get(0)).contains("checkstyle:check");
    }

    @Test
    void buildReportAggregatesRealBuildTestAndStaticAnalysisResults() throws IOException {
        Files.writeString(tempDir.resolve("pom.xml"), "<project><artifactId>checkstyle</artifactId></project>");
        Path reportsDir = Files.createDirectories(tempDir.resolve("target/surefire-reports"));
        Files.writeString(reportsDir.resolve("TEST-Demo.xml"), """
                <testsuite name="Demo" tests="2" failures="0" errors="0" skipped="0">
                  <testcase classname="Demo" name="one"/>
                  <testcase classname="Demo" name="two"/>
                </testsuite>
                """);

        WorkspaceVerificationTools tools = new WorkspaceVerificationTools(tempDir, (dir, cmd, timeout) ->
                new CommandResult(0, "BUILD SUCCESS"));

        tools.runBuild(true);
        tools.runTests();
        tools.runStaticAnalysis("auto");

        VerificationReport report = tools.buildReport();
        assertThat(report.buildAttempted()).isTrue();
        assertThat(report.buildSucceeded()).isTrue();
        assertThat(report.testsAttempted()).isTrue();
        assertThat(report.testsSucceeded()).isTrue();
        assertThat(report.totalTests()).isEqualTo(2);
        assertThat(report.passedTests()).isEqualTo(2);
        assertThat(report.failedTests()).isZero();
        assertThat(report.staticAnalysisAttempted()).isTrue();
        assertThat(report.staticAnalysisSucceeded()).isTrue();
        assertThat(report.executedTools()).containsExactly("run_build", "run_tests", "run_static_analysis");
    }

    @Test
    void populatesFallbackBuildErrorsWhenProcessFailsWithoutErrorPrefix() throws IOException {
        Files.writeString(tempDir.resolve("pom.xml"), "<project></project>");
        WorkspaceVerificationTools tools = new WorkspaceVerificationTools(tempDir, (dir, cmd, timeout) ->
                new CommandResult(-1, "Failed to start command mvn.cmd: Cannot run program \"mvn.cmd\""));

        BuildResult buildResult = tools.runBuild(true);
        assertThat(buildResult.success()).isFalse();
        assertThat(buildResult.errorCount()).isEqualTo(1);
        assertThat(buildResult.errors()).containsExactly("Failed to start command mvn.cmd: Cannot run program \"mvn.cmd\"");

        VerificationReport report = tools.buildReport();
        assertThat(report.buildErrorCount()).isEqualTo(1);
        assertThat(report.buildErrors()).containsExactly("Failed to start command mvn.cmd: Cannot run program \"mvn.cmd\"");
    }

    @Test
    void resolvesCachedMavenBinaryWhenWorkspaceHasNoWrapper() throws IOException {
        Files.writeString(tempDir.resolve("pom.xml"), "<project></project>");
        List<List<String>> captured = new ArrayList<>();
        WorkspaceVerificationTools tools = new WorkspaceVerificationTools(tempDir, (dir, cmd, timeout) -> {
            captured.add(cmd);
            return new CommandResult(0, "BUILD SUCCESS");
        });

        BuildResult result = tools.runBuild(true);
        assertThat(result.success()).isTrue();
        assertThat(captured.get(0).get(0)).contains("mvn");
    }

    @Test
    void deduplicatesRepeatedStaticAnalysisSummaryMessages() throws IOException {
        Files.writeString(tempDir.resolve("pom.xml"), "<project></project>");
        WorkspaceVerificationTools tools = new WorkspaceVerificationTools(tempDir, (dir, cmd, timeout) ->
                new CommandResult(0, "ok"));

        tools.runStaticAnalysis("auto");
        tools.runStaticAnalysis("auto");

        assertThat(tools.buildReport().staticAnalysisSummary()).hasSize(1);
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
}
