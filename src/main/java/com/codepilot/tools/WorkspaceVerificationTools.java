package com.codepilot.tools;

import com.codepilot.graph.PipelineEventBus;
import com.codepilot.model.DeveloperResponse.VerificationReport;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Workspace-scoped build, test, and static analysis verification tools restricted exclusively
 * to the Developer Agent. Tracks real tool execution outcomes to build a host-verified
 * {@link VerificationReport}.
 */
public class WorkspaceVerificationTools {

    private static final long COMMAND_TIMEOUT_SECONDS = 180;
    private static final int MAX_LOG_CHARS = 100_000;
    private static final int MAX_SUMMARY_CHARS = 8_000;
    private static final int MAX_ERROR_LINES = 50;
    private static final int MAX_SELECTOR_LENGTH = 200;

    private static final Pattern SAFE_TEST_SELECTOR = Pattern.compile("^[A-Za-z0-9._$#]+$");
    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private final Path workspaceRoot;
    private final CommandRunner commandRunner;
    private final List<String> executedTools = new CopyOnWriteArrayList<>();

    private volatile BuildLogsResult lastBuildLogs;
    private volatile TestExecutionRecord lastTestExecution;
    private volatile boolean staticAnalysisAttempted;
    private volatile boolean staticAnalysisSucceeded;
    private final List<String> staticAnalysisSummaries = new CopyOnWriteArrayList<>();

    public WorkspaceVerificationTools(Path workspaceRoot) {
        this(workspaceRoot, WorkspaceVerificationTools::executeProcess);
    }

    WorkspaceVerificationTools(Path workspaceRoot, CommandRunner commandRunner) {
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        this.commandRunner = commandRunner;
    }

    @Tool(
            name = "run_build",
            description = "Run a Maven or Gradle build inside the workspace to verify compilation. "
                    + "Defaults to skipping tests (use run_tests to execute tests)."
    )
    public BuildResult runBuild(
            @ToolParam(required = false, description = "If true (default), compile main and test code without running tests.")
            Boolean skipTests) {
        executedTools.add("run_build");
        BuildTool buildTool = detectBuildTool();
        if (buildTool == BuildTool.UNKNOWN) {
            BuildResult missing = new BuildResult(
                    buildTool.name(), false, -1, 0, 1,
                    List.of("No supported build file (pom.xml, build.gradle, or build.gradle.kts) found in workspace."),
                    "No supported build tool detected.");
            lastBuildLogs = new BuildLogsResult(true, buildTool.name(), false, -1, missing.errors(), missing.logSummary(), false);
            return missing;
        }

        boolean shouldSkipTests = !Boolean.FALSE.equals(skipTests);
        List<String> command = buildCommand(buildTool, shouldSkipTests);
        PipelineEventBus.emitTool("run_build", buildTool.name() + " compiling...");

        long start = System.currentTimeMillis();
        CommandResult result = commandRunner.run(workspaceRoot, command, COMMAND_TIMEOUT_SECONDS);
        long durationMs = System.currentTimeMillis() - start;

        List<String> errors = result.exitCode() == 0
                ? List.of()
                : extractErrorLinesOrFallback(result.output(), result.exitCode());
        PipelineEventBus.emitTool("run_build",
                (result.exitCode() == 0 ? "PASS" : "FAIL (" + errors.size() + " errors)") + " · " + String.format(Locale.ROOT, "%.1fs", durationMs / 1000.0));
        String summary = tailChars(result.output(), MAX_SUMMARY_CHARS);
        boolean truncated = result.output().length() > MAX_LOG_CHARS;
        String storedLog = truncated ? result.output().substring(result.output().length() - MAX_LOG_CHARS) : result.output();

        lastBuildLogs = new BuildLogsResult(
                true, buildTool.name(), result.exitCode() == 0, result.exitCode(), errors, storedLog, truncated);

        return new BuildResult(
                buildTool.name(), result.exitCode() == 0, result.exitCode(), durationMs, errors.size(), errors, summary);
    }

    @Tool(
            name = "run_tests",
            description = "Execute the workspace's unit/integration test suite using Maven or Gradle and return the summary."
    )
    public TestExecutionResult runTests() {
        executedTools.add("run_tests");
        BuildTool buildTool = detectBuildTool();
        if (buildTool == BuildTool.UNKNOWN) {
            lastTestExecution = new TestExecutionRecord(false, -1);
            return new TestExecutionResult(
                    buildTool.name(), false, -1, 0,
                    "No supported build file (pom.xml, build.gradle, or build.gradle.kts) found in workspace.",
                    List.of(), "No supported build tool detected.");
        }

        List<String> command = testCommand(buildTool);
        return executeTests(buildTool, command);
    }

    @Tool(
            name = "run_specific_test",
            description = "Execute a single test class or method using Maven (-Dtest=...) or Gradle (--tests ...). "
                    + "Example selector: AddServiceTest or com.example.AddServiceTest#addsNumbers."
    )
    public TestExecutionResult runSpecificTest(
            @ToolParam(required = true, description = "Test class or class#method selector (letters, digits, '.', '_', '$', '#').")
            String testSelector) {
        if (testSelector == null || testSelector.isBlank()) {
            throw new IllegalArgumentException("Test selector cannot be empty.");
        }
        String trimmed = testSelector.trim();
        if (trimmed.length() > MAX_SELECTOR_LENGTH || trimmed.startsWith("-")
                || !SAFE_TEST_SELECTOR.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid test selector: " + testSelector);
        }

        executedTools.add("run_specific_test");
        BuildTool buildTool = detectBuildTool();
        if (buildTool == BuildTool.UNKNOWN) {
            lastTestExecution = new TestExecutionRecord(false, -1);
            return new TestExecutionResult(
                    buildTool.name(), false, -1, 0,
                    "No supported build file found in workspace.",
                    List.of(), "No supported build tool detected.");
        }

        List<String> command = specificTestCommand(buildTool, trimmed);
        return executeTests(buildTool, command);
    }

    @Tool(
            name = "get_build_logs",
            description = "Retrieve compilation errors and build logs from the most recent build or test compilation."
    )
    public BuildLogsResult getBuildLogs(
            @ToolParam(required = false, description = "If true, omit full log text and return extracted error lines only.")
            Boolean errorsOnly) {
        executedTools.add("get_build_logs");
        PipelineEventBus.emitTool("get_build_logs", Boolean.TRUE.equals(errorsOnly) ? "errors only" : "full log");
        BuildLogsResult logs = lastBuildLogs;
        if (logs == null) {
            return new BuildLogsResult(
                    false, detectBuildTool().name(), false, -1, List.of(),
                    "No build has been executed yet. Call run_build first.", false);
        }
        if (Boolean.TRUE.equals(errorsOnly)) {
            return new BuildLogsResult(
                    true, logs.buildTool(), logs.success(), logs.exitCode(), logs.errors(), "", false);
        }
        return logs;
    }

    @Tool(
            name = "get_test_results",
            description = "Retrieve parsed JUnit test reports (counts, suites, and failure details) from Surefire or Gradle test XML reports."
    )
    public TestReportsResult getTestResults() {
        executedTools.add("get_test_results");
        PipelineEventBus.emitTool("get_test_results", "reading XML reports");
        return parseTestReports();
    }

    @Tool(
            name = "run_static_analysis",
            description = "Run configured static analysis tools (Checkstyle, SpotBugs, PMD) in the workspace. "
                    + "Reports cleanly if no static analysis plugin is configured."
    )
    public StaticAnalysisResult runStaticAnalysis(
            @ToolParam(required = false, description = "Optional tool name: checkstyle, spotbugs, pmd, or auto (default).")
            String tool) {
        executedTools.add("run_static_analysis");
        PipelineEventBus.emitTool("run_static_analysis",
                (tool == null || tool.isBlank() ? "auto" : tool.trim()) + "...");
        staticAnalysisAttempted = true;

        BuildTool buildTool = detectBuildTool();
        if (buildTool == BuildTool.UNKNOWN) {
            staticAnalysisSucceeded = false;
            String msg = "No supported build file found in workspace.";
            staticAnalysisSummaries.add(msg);
            return new StaticAnalysisResult(buildTool.name(), "auto", false, false, List.of(msg), msg);
        }

        String requested = (tool == null || tool.isBlank()) ? "auto" : tool.trim().toLowerCase(Locale.ROOT);
        if (!List.of("auto", "checkstyle", "spotbugs", "pmd").contains(requested)) {
            throw new IllegalArgumentException(
                    "Unsupported static analysis tool '" + tool + "'. Allowed: auto, checkstyle, spotbugs, pmd.");
        }

        String buildFileContent = readBuildFileContent(buildTool);
        List<String> toolsToRun = resolveStaticAnalysisTools(requested, buildFileContent);
        if (toolsToRun.isEmpty()) {
            staticAnalysisSucceeded = true;
            String msg = "No static analysis plugins (Checkstyle, SpotBugs, PMD) are configured in this project.";
            addUniqueSummary(msg);
            return new StaticAnalysisResult(buildTool.name(), requested, false, true, List.of(), msg);
        }

        List<String> issues = new ArrayList<>();
        StringBuilder combinedSummary = new StringBuilder();
        boolean allPassed = true;

        for (String analysisTool : toolsToRun) {
            List<String> command = staticAnalysisCommand(buildTool, analysisTool);
            CommandResult result = commandRunner.run(workspaceRoot, command, COMMAND_TIMEOUT_SECONDS);
            boolean passed = result.exitCode() == 0;
            if (!passed) {
                allPassed = false;
                issues.addAll(extractErrorLines(result.output()));
            }
            String entry = analysisTool + ": " + (passed ? "PASSED" : "FAILED (exit " + result.exitCode() + ")");
            addUniqueSummary(entry);
            if (!combinedSummary.isEmpty()) {
                combinedSummary.append("\n");
            }
            combinedSummary.append(entry);
            if (!passed) {
                combinedSummary.append("\n").append(tailChars(result.output(), 2_000));
            }
        }

        staticAnalysisSucceeded = allPassed;
        return new StaticAnalysisResult(
                buildTool.name(), requested, true, allPassed, issues, combinedSummary.toString());
    }

    /**
     * Builds a deterministic, host-verified {@link VerificationReport} from the real tool executions
     * recorded during this Developer Agent run.
     */
    public VerificationReport buildReport() {
        BuildLogsResult build = lastBuildLogs;
        TestExecutionRecord testExec = lastTestExecution;
        TestReportsResult reports = parseTestReports();

        boolean buildAttempted = build != null;
        boolean buildSucceeded = build != null && build.success();
        int buildErrorCount = build != null ? build.errors().size() : 0;
        List<String> buildErrors = build != null ? build.errors() : List.of();

        boolean testsAttempted = testExec != null;
        boolean testsSucceeded = testExec != null && testExec.success();
        List<String> failedDetails = reports.failedTestDetails().stream()
                .map(d -> d.className() + "#" + d.testName() + ": " + d.message())
                .toList();

        return new VerificationReport(
                buildAttempted,
                buildSucceeded,
                buildErrorCount,
                buildErrors,
                testsAttempted,
                testsSucceeded,
                reports.totalTests(),
                reports.passed(),
                reports.failures(),
                reports.errors(),
                reports.skipped(),
                failedDetails,
                staticAnalysisAttempted,
                staticAnalysisSucceeded,
                List.copyOf(staticAnalysisSummaries),
                List.copyOf(executedTools)
        );
    }

    private TestExecutionResult executeTests(BuildTool buildTool, List<String> command) {
        long start = System.currentTimeMillis();
        PipelineEventBus.emitTool("run_tests", buildTool.name() + " executing...");
        CommandResult result = commandRunner.run(workspaceRoot, command, COMMAND_TIMEOUT_SECONDS);
        long durationMs = System.currentTimeMillis() - start;

        boolean success = result.exitCode() == 0;
        lastTestExecution = new TestExecutionRecord(success, result.exitCode());

        // Capture compilation errors or process startup failures when test execution fails.
        List<String> errors = success ? List.of() : extractErrorLinesOrFallback(result.output(), result.exitCode());
        if (!success && (result.exitCode() < 0 || looksLikeCompilationFailure(result.output()))) {
            boolean truncated = result.output().length() > MAX_LOG_CHARS;
            String storedLog = truncated ? result.output().substring(result.output().length() - MAX_LOG_CHARS) : result.output();
            lastBuildLogs = new BuildLogsResult(true, buildTool.name(), false, result.exitCode(), errors, storedLog, truncated);
        }

        TestReportsResult reports = parseTestReports();
        String summary = reports.hasReports()
                ? String.format("Total: %d, Passed: %d, Failures: %d, Errors: %d, Skipped: %d",
                        reports.totalTests(), reports.passed(), reports.failures(), reports.errors(), reports.skipped())
                : (success ? "Tests passed (no XML reports found)." : "Tests failed (exit code " + result.exitCode() + ").");

        List<String> failedNames = reports.failedTestDetails().stream()
                .map(d -> d.className() + "#" + d.testName())
                .toList();
        PipelineEventBus.emitTool("run_tests", (success ? "PASS" : "FAIL") + " · " + summary);

        return new TestExecutionResult(
                buildTool.name(), success, result.exitCode(), durationMs,
                summary, failedNames, tailChars(result.output(), MAX_SUMMARY_CHARS));
    }

    private BuildTool detectBuildTool() {
        if (Files.isRegularFile(workspaceRoot.resolve("pom.xml"))) {
            return BuildTool.MAVEN;
        }
        if (Files.isRegularFile(workspaceRoot.resolve("build.gradle"))
                || Files.isRegularFile(workspaceRoot.resolve("build.gradle.kts"))) {
            return BuildTool.GRADLE;
        }
        return BuildTool.UNKNOWN;
    }

    private String resolveExecutable(BuildTool buildTool) {
        if (buildTool == BuildTool.MAVEN) {
            Path wrapper = workspaceRoot.resolve(IS_WINDOWS ? "mvnw.cmd" : "mvnw");
            if (Files.isRegularFile(wrapper)) {
                return wrapper.toAbsolutePath().toString();
            }
            String exeName = IS_WINDOWS ? "mvn.cmd" : "mvn";
            String fromPath = findOnPath(exeName);
            if (fromPath != null) {
                return fromPath;
            }
            String fromHome = findInEnvHome(List.of("MAVEN_HOME", "M2_HOME"), exeName);
            if (fromHome != null) {
                return fromHome;
            }
            String fromWrapperCache = findCachedMavenBinary(exeName);
            if (fromWrapperCache != null) {
                return fromWrapperCache;
            }
            return exeName;
        }
        Path wrapper = workspaceRoot.resolve(IS_WINDOWS ? "gradlew.bat" : "gradlew");
        if (Files.isRegularFile(wrapper)) {
            return wrapper.toAbsolutePath().toString();
        }
        String exeName = IS_WINDOWS ? "gradle.bat" : "gradle";
        String fromPath = findOnPath(exeName);
        if (fromPath != null) {
            return fromPath;
        }
        String fromHome = findInEnvHome(List.of("GRADLE_HOME"), exeName);
        if (fromHome != null) {
            return fromHome;
        }
        return exeName;
    }

    private static String findOnPath(String exeName) {
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isBlank()) {
            return null;
        }
        String separator = System.getProperty("path.separator", ";");
        for (String rawDir : pathEnv.split(Pattern.quote(separator))) {
            String cleaned = rawDir.trim().replace("\"", "");
            if (cleaned.isEmpty()) {
                continue;
            }
            try {
                Path candidate = Path.of(cleaned).resolve(exeName);
                if (Files.isRegularFile(candidate)) {
                    return candidate.toAbsolutePath().toString();
                }
            } catch (Exception ignored) {
                // Skip malformed PATH entries.
            }
        }
        return null;
    }

    private static String findInEnvHome(List<String> envVars, String exeName) {
        for (String var : envVars) {
            String home = System.getenv(var);
            if (home == null || home.isBlank()) {
                continue;
            }
            try {
                Path candidate = Path.of(home.trim()).resolve("bin").resolve(exeName);
                if (Files.isRegularFile(candidate)) {
                    return candidate.toAbsolutePath().toString();
                }
            } catch (Exception ignored) {
                // Skip invalid env var paths.
            }
        }
        return null;
    }

    private static String findCachedMavenBinary(String exeName) {
        String userHome = System.getProperty("user.home");
        if (userHome == null || userHome.isBlank()) {
            return null;
        }
        Path distsDir = Path.of(userHome, ".m2", "wrapper", "dists");
        if (!Files.isDirectory(distsDir)) {
            return null;
        }
        try (Stream<Path> walk = Files.walk(distsDir, 5)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().equalsIgnoreCase(exeName))
                    .filter(p -> p.getParent() != null && p.getParent().getFileName().toString().equalsIgnoreCase("bin"))
                    .sorted((a, b) -> b.toString().compareTo(a.toString()))
                    .map(p -> p.toAbsolutePath().toString())
                    .findFirst()
                    .orElse(null);
        } catch (IOException ignored) {
            return null;
        }
    }

    private void addUniqueSummary(String summary) {
        if (!staticAnalysisSummaries.contains(summary)) {
            staticAnalysisSummaries.add(summary);
        }
    }

    private List<String> buildCommand(BuildTool buildTool, boolean skipTests) {
        String exe = resolveExecutable(buildTool);
        if (buildTool == BuildTool.MAVEN) {
            return skipTests
                    ? List.of(exe, "compile", "test-compile", "-B")
                    : List.of(exe, "test", "-B");
        }
        return skipTests
                ? List.of(exe, "compileJava", "compileTestJava", "--no-daemon")
                : List.of(exe, "build", "--no-daemon");
    }

    private List<String> testCommand(BuildTool buildTool) {
        String exe = resolveExecutable(buildTool);
        return buildTool == BuildTool.MAVEN
                ? List.of(exe, "test", "-B")
                : List.of(exe, "test", "--no-daemon");
    }

    private List<String> specificTestCommand(BuildTool buildTool, String selector) {
        String exe = resolveExecutable(buildTool);
        if (buildTool == BuildTool.MAVEN) {
            return List.of(exe, "test", "-Dtest=" + selector, "-DfailIfNoTests=true", "-B");
        }
        String gradleSelector = selector.replace('#', '.');
        return List.of(exe, "test", "--tests", gradleSelector, "--no-daemon");
    }

    private List<String> staticAnalysisCommand(BuildTool buildTool, String tool) {
        String exe = resolveExecutable(buildTool);
        if (buildTool == BuildTool.MAVEN) {
            return switch (tool) {
                case "checkstyle" -> List.of(exe, "checkstyle:check", "-B");
                case "spotbugs" -> List.of(exe, "spotbugs:check", "-B");
                case "pmd" -> List.of(exe, "pmd:check", "-B");
                default -> throw new IllegalArgumentException("Unsupported tool: " + tool);
            };
        }
        return switch (tool) {
            case "checkstyle" -> List.of(exe, "checkstyleMain", "checkstyleTest", "--no-daemon");
            case "spotbugs" -> List.of(exe, "spotbugsMain", "--no-daemon");
            case "pmd" -> List.of(exe, "pmdMain", "--no-daemon");
            default -> throw new IllegalArgumentException("Unsupported tool: " + tool);
        };
    }

    private String readBuildFileContent(BuildTool buildTool) {
        List<String> candidates = buildTool == BuildTool.MAVEN
                ? List.of("pom.xml")
                : List.of("build.gradle", "build.gradle.kts");
        for (String name : candidates) {
            Path file = workspaceRoot.resolve(name);
            if (Files.isRegularFile(file)) {
                try {
                    return Files.readString(file, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                } catch (IOException ignored) {
                    return "";
                }
            }
        }
        return "";
    }

    private static List<String> resolveStaticAnalysisTools(String requested, String lowerBuildFile) {
        if ("auto".equals(requested)) {
            List<String> detected = new ArrayList<>();
            if (lowerBuildFile.contains("checkstyle")) {
                detected.add("checkstyle");
            }
            if (lowerBuildFile.contains("spotbugs")) {
                detected.add("spotbugs");
            }
            if (lowerBuildFile.contains("pmd")) {
                detected.add("pmd");
            }
            return detected;
        }
        return lowerBuildFile.contains(requested) ? List.of(requested) : List.of();
    }

    private TestReportsResult parseTestReports() {
        List<Path> reportDirs = List.of(
                workspaceRoot.resolve("target/surefire-reports"),
                workspaceRoot.resolve("build/test-results/test")
        );

        List<Path> xmlFiles = new ArrayList<>();
        for (Path dir : reportDirs) {
            if (Files.isDirectory(dir)) {
                try (Stream<Path> stream = Files.list(dir)) {
                    stream.filter(p -> p.getFileName().toString().startsWith("TEST-")
                                    && p.getFileName().toString().endsWith(".xml"))
                            .sorted()
                            .forEach(xmlFiles::add);
                } catch (IOException ignored) {
                    // Best-effort report parsing.
                }
            }
        }

        if (xmlFiles.isEmpty()) {
            return new TestReportsResult(false, 0, 0, 0, 0, 0, List.of(), List.of());
        }

        int total = 0;
        int failures = 0;
        int errors = 0;
        int skipped = 0;
        List<SuiteReport> suites = new ArrayList<>();
        List<FailedTestDetail> failedDetails = new ArrayList<>();

        DocumentBuilderFactory factory = safeXmlFactory();
        for (Path xmlFile : xmlFiles) {
            try {
                Document doc = factory.newDocumentBuilder().parse(xmlFile.toFile());
                Element suite = doc.getDocumentElement();
                String suiteName = suite.getAttribute("name");
                int sTests = parseIntAttr(suite, "tests");
                int sFailures = parseIntAttr(suite, "failures");
                int sErrors = parseIntAttr(suite, "errors");
                int sSkipped = parseIntAttr(suite, "skipped");

                total += sTests;
                failures += sFailures;
                errors += sErrors;
                skipped += sSkipped;
                suites.add(new SuiteReport(suiteName, sTests, sFailures, sErrors, sSkipped));

                NodeList cases = suite.getElementsByTagName("testcase");
                for (int i = 0; i < cases.getLength(); i++) {
                    Element tc = (Element) cases.item(i);
                    String className = tc.getAttribute("classname");
                    String testName = tc.getAttribute("name");
                    NodeList failNodes = tc.getElementsByTagName("failure");
                    if (failNodes.getLength() > 0) {
                        Element f = (Element) failNodes.item(0);
                        failedDetails.add(new FailedTestDetail(className, testName, "FAILURE", f.getAttribute("message")));
                    }
                    NodeList errNodes = tc.getElementsByTagName("error");
                    if (errNodes.getLength() > 0) {
                        Element e = (Element) errNodes.item(0);
                        failedDetails.add(new FailedTestDetail(className, testName, "ERROR", e.getAttribute("message")));
                    }
                }
            } catch (Exception ignored) {
                // Skip malformed report files without breaking overall verification report.
            }
        }

        int passed = Math.max(0, total - failures - errors - skipped);
        return new TestReportsResult(true, total, passed, failures, errors, skipped, suites, failedDetails);
    }

    private static DocumentBuilderFactory safeXmlFactory() {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        try {
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to configure secure XML parser.", ex);
        }
        return factory;
    }

    private static int parseIntAttr(Element el, String attr) {
        String raw = el.getAttribute(attr);
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static boolean looksLikeCompilationFailure(String output) {
        String lower = output.toLowerCase(Locale.ROOT);
        return lower.contains("compilation failure")
                || lower.contains("compilation error")
                || lower.contains(":compilejava failed")
                || lower.contains(":compiletestjava failed")
                || lower.contains("cannot find symbol");
    }

    private static List<String> extractErrorLinesOrFallback(String output, int exitCode) {
        List<String> extracted = extractErrorLines(output);
        if (!extracted.isEmpty()) {
            return extracted;
        }
        if (output != null && !output.isBlank()) {
            List<String> fallback = new ArrayList<>();
            for (String line : output.split("\\R")) {
                String trimmed = line.strip();
                if (!trimmed.isEmpty()) {
                    fallback.add(trimmed);
                    if (fallback.size() >= 10) {
                        break;
                    }
                }
            }
            if (!fallback.isEmpty()) {
                return Collections.unmodifiableList(fallback);
            }
        }
        return List.of("Command failed with exit code " + exitCode + ".");
    }

    private static List<String> extractErrorLines(String output) {
        if (output == null || output.isBlank()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        for (String line : output.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            String lower = trimmed.toLowerCase(Locale.ROOT);
            if (trimmed.startsWith("[ERROR]")
                    || lower.contains("error:")
                    || lower.contains("compilation failure")
                    || lower.contains("failure:")
                    || lower.contains("failed:")) {
                lines.add(trimmed);
                if (lines.size() >= MAX_ERROR_LINES) {
                    break;
                }
            }
        }
        return Collections.unmodifiableList(lines);
    }

    private static String tailChars(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) {
            return text == null ? "" : text;
        }
        return "...(truncated)\n" + text.substring(text.length() - maxChars);
    }

    private static CommandResult executeProcess(Path workingDir, List<String> command, long timeoutSeconds) {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workingDir.toFile());
        pb.redirectErrorStream(true);

        Process process;
        try {
            process = pb.start();
        } catch (IOException ex) {
            return new CommandResult(-1, "Failed to start command " + command.get(0) + ": " + ex.getMessage());
        }

        StringBuilder output = new StringBuilder();
        Thread reader = new Thread(() -> readStreamBounded(process.getInputStream(), output, MAX_LOG_CHARS * 2), "verify-tool-output");
        reader.setDaemon(true);
        reader.start();

        boolean finished;
        try {
            finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return new CommandResult(-1, "Verification command was interrupted.");
        }

        if (!finished) {
            process.destroyForcibly();
            joinQuietly(reader);
            return new CommandResult(-1, "Verification command timed out after " + timeoutSeconds + " seconds.");
        }

        joinQuietly(reader);
        return new CommandResult(process.exitValue(), output.toString().stripTrailing());
    }

    private static void readStreamBounded(InputStream inputStream, StringBuilder target, int maxChars) {
        byte[] buffer = new byte[4096];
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

    private enum BuildTool {
        MAVEN, GRADLE, UNKNOWN
    }

    private record TestExecutionRecord(boolean success, int exitCode) {
    }

    @FunctionalInterface
    interface CommandRunner {
        CommandResult run(Path workingDir, List<String> command, long timeoutSeconds);
    }

    record CommandResult(int exitCode, String output) {
    }

    public record BuildResult(
            String buildTool,
            boolean success,
            int exitCode,
            long durationMs,
            int errorCount,
            List<String> errors,
            String logSummary) {
    }

    public record TestExecutionResult(
            String buildTool,
            boolean success,
            int exitCode,
            long durationMs,
            String summary,
            List<String> failedTests,
            String logSummary) {
    }

    public record BuildLogsResult(
            boolean hasBuildRun,
            String buildTool,
            boolean success,
            int exitCode,
            List<String> errors,
            String fullLog,
            boolean truncated) {
    }

    public record SuiteReport(String suiteName, int tests, int failures, int errors, int skipped) {
    }

    public record FailedTestDetail(String className, String testName, String type, String message) {
    }

    public record TestReportsResult(
            boolean hasReports,
            int totalTests,
            int passed,
            int failures,
            int errors,
            int skipped,
            List<SuiteReport> suites,
            List<FailedTestDetail> failedTestDetails) {
    }

    public record StaticAnalysisResult(
            String buildTool,
            String tool,
            boolean configured,
            boolean success,
            List<String> issues,
            String summary) {
    }
}
