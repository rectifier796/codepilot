package com.codepilot.tools;

import com.codepilot.graph.PipelineEventBus;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Workspace-scoped read-only code intelligence tools exposed to AI agents via Spring AI {@link Tool}.
 * All file accesses are strictly sandboxed within the bound workspace root directory.
 */
public class WorkspaceRepositoryTools {

    private static final int DEFAULT_MAX_DEPTH = 4;
    private static final int MAX_ALLOWED_DEPTH = 10;
    private static final int MAX_STRUCTURE_ENTRIES = 500;
    private static final int DEFAULT_SEARCH_RESULTS = 30;
    private static final int MAX_SEARCH_RESULTS = 100;
    private static final int DEFAULT_REF_RESULTS = 50;
    private static final int MAX_REF_RESULTS = 150;
    private static final int MAX_SCANNED_FILES = 2_000;
    private static final long MAX_TEXT_FILE_BYTES = 1_000_000L;
    private static final int MAX_READ_CHARS = 200_000;
    private static final int MAX_LINE_PREVIEW_CHARS = 300;
    private static final int MAX_DEPENDENTS = 50;

    private static final Set<String> IGNORED_DIRS = Set.of(
            ".git", "node_modules", "target", "build", "dist", "out",
            ".next", ".gradle", ".mvn", ".idea", ".vscode",
            "__pycache__", ".venv", "venv", "coverage"
    );

    private static final Set<String> BINARY_EXTENSIONS = Set.of(
            ".class", ".jar", ".war", ".ear", ".zip", ".tar", ".gz", ".7z",
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".bmp",
            ".pdf", ".exe", ".dll", ".so", ".dylib", ".bin", ".lock",
            ".woff", ".woff2", ".ttf", ".eot", ".otf",
            ".mp3", ".mp4", ".mov", ".avi", ".wav", ".pyc"
    );

    private static final Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "with", "that", "this", "from", "into",
            "are", "was", "were", "has", "have", "had", "not", "but",
            "all", "any", "can", "how", "where", "what", "when", "who"
    );

    private static final Pattern JAVA_PACKAGE_PATTERN = Pattern.compile("^\\s*package\\s+([A-Za-z0-9_.]+)\\s*;");
    private static final Pattern JAVA_IMPORT_PATTERN =
            Pattern.compile("^\\s*import\\s+(?:static\\s+)?([A-Za-z0-9_.*]+)\\s*;");
    private static final Pattern JS_IMPORT_EXPORT_PATTERN = Pattern.compile(
            "(?:import|export)\\s+(?:[^'\";]+?\\s+from\\s+)?['\"]([^'\"]+)['\"]|require\\(\\s*['\"]([^'\"]+)['\"]\\s*\\)");
    private static final Pattern PYTHON_FROM_IMPORT_PATTERN =
            Pattern.compile("^\\s*from\\s+([A-Za-z0-9_.]+)\\s+import\\s+");
    private static final Pattern PYTHON_IMPORT_PATTERN =
            Pattern.compile("^\\s*import\\s+([A-Za-z0-9_.,\\s]+)");
    private static final Pattern GO_IMPORT_PATTERN = Pattern.compile("^\\s*(?:import\\s+)?\"([^\"]+)\"");

    private static final List<String> JS_RESOLVE_EXTENSIONS =
            List.of("", ".ts", ".tsx", ".js", ".jsx", ".mjs", ".cjs", "/index.ts", "/index.tsx", "/index.js", "/index.jsx");

    private final Path workspaceRoot;
    private final Path realWorkspaceRoot;

    public WorkspaceRepositoryTools(Path workspaceRoot) {
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        try {
            this.realWorkspaceRoot = this.workspaceRoot.toRealPath();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to resolve workspace root: " + this.workspaceRoot, ex);
        }
    }

    @Tool(
            name = "get_repository_structure",
            description = "Get the directory and file tree structure of the workspace repository. "
                    + "Ignores VCS and build artifact directories such as .git, node_modules, target, and build."
    )
    public RepositoryStructure getRepositoryStructure(
            @ToolParam(required = false, description = "Optional relative subdirectory path from workspace root.")
            String subPath,
            @ToolParam(required = false, description = "Maximum directory depth to traverse (default 4, max 10).")
            Integer maxDepth) {
        Path startDir = resolveSafeDirectory(subPath);
        int effectiveDepth = clamp(maxDepth, DEFAULT_MAX_DEPTH, 1, MAX_ALLOWED_DEPTH);
        PipelineEventBus.emitTool("get_repository_structure", startDir.equals(workspaceRoot) ? "." : toRelativePosix(startDir));

        List<String> entries = new ArrayList<>();
        boolean[] truncated = {false};

        try {
            Files.walkFileTree(startDir, EnumSet.noneOf(FileVisitOption.class), effectiveDepth, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(startDir)) {
                        return FileVisitResult.CONTINUE;
                    }
                    String name = dir.getFileName().toString();
                    if (IGNORED_DIRS.contains(name)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (entries.size() >= MAX_STRUCTURE_ENTRIES) {
                        truncated[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    entries.add(toRelativePosix(dir) + "/");
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (entries.size() >= MAX_STRUCTURE_ENTRIES) {
                        truncated[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    entries.add(toRelativePosix(file));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to inspect repository structure.", ex);
        }

        entries.sort(String::compareTo);
        String rootLabel = startDir.equals(workspaceRoot) ? "." : toRelativePosix(startDir);
        return new RepositoryStructure(rootLabel, entries, truncated[0]);
    }

    @Tool(
            name = "search_code",
            description = "Search repository code using exact keywords or multi-term semantic-style queries. "
                    + "Ranks matches by exact phrase hits, term coverage, and file path relevance."
    )
    public CodeSearchResult searchCode(
            @ToolParam(required = true, description = "Keyword, phrase, or descriptive search terms.")
            String query,
            @ToolParam(required = false, description = "Optional relative subdirectory path to limit the search.")
            String subPath,
            @ToolParam(required = false, description = "Maximum matches to return (default 30, max 100).")
            Integer maxResults) {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("Search query cannot be empty.");
        }
        Path startDir = resolveSafeDirectory(subPath);
        int limit = clamp(maxResults, DEFAULT_SEARCH_RESULTS, 1, MAX_SEARCH_RESULTS);
        String normalizedQuery = query.trim().toLowerCase(Locale.ROOT);
        PipelineEventBus.emitTool("search_code", "\"" + query.trim() + "\"");
        List<String> terms = tokenizeQuery(normalizedQuery);

        List<CodeMatch> matches = new ArrayList<>();
        for (Path file : listTextFiles(startDir)) {
            String relPath = toRelativePosix(file);
            String lowerPath = relPath.toLowerCase(Locale.ROOT);
            int pathBonus = 0;
            if (lowerPath.contains(normalizedQuery)) {
                pathBonus += 4;
            }
            for (String term : terms) {
                if (lowerPath.contains(term)) {
                    pathBonus += 2;
                }
            }

            List<String> lines = readLinesIfText(file);
            if (lines == null) {
                continue;
            }

            boolean fileHadMatch = false;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                String lowerLine = line.toLowerCase(Locale.ROOT);
                int score = scoreLine(lowerLine, normalizedQuery, terms);
                if (score > 0) {
                    fileHadMatch = true;
                    matches.add(new CodeMatch(relPath, i + 1, truncateLine(line), score + pathBonus));
                }
            }

            if (!fileHadMatch && pathBonus > 0) {
                matches.add(new CodeMatch(relPath, 0, "(matched file path)", pathBonus));
            }
        }

        matches.sort(Comparator.comparingInt(CodeMatch::score).reversed()
                .thenComparing(CodeMatch::path)
                .thenComparingInt(CodeMatch::lineNumber));

        boolean truncated = matches.size() > limit;
        List<CodeMatch> top = truncated ? matches.subList(0, limit) : matches;
        return new CodeSearchResult(query.trim(), top, matches.size(), truncated);
    }

    @Tool(
            name = "read_file",
            description = "Retrieve the complete UTF-8 content of a text file inside the workspace using its relative path."
    )
    public FileContent readFile(
            @ToolParam(required = true, description = "Relative file path from the workspace root.")
            String path) {
        Path file = resolveSafeFile(path);
        String relPath = toRelativePosix(file);
        PipelineEventBus.emitTool("read_file", relPath);

        if (isBinaryExtension(relPath)) {
            throw new IllegalArgumentException("Cannot read binary file: " + relPath);
        }

        long sizeBytes;
        try {
            sizeBytes = Files.size(file);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to inspect file size: " + relPath, ex);
        }
        if (sizeBytes > MAX_TEXT_FILE_BYTES) {
            throw new IllegalArgumentException(
                    "File exceeds maximum readable size of " + MAX_TEXT_FILE_BYTES + " bytes: " + relPath);
        }

        String content = readUtf8Text(file);
        if (content == null) {
            throw new IllegalArgumentException("File does not appear to be valid UTF-8 text: " + relPath);
        }

        int lineCount = content.isEmpty() ? 0 : content.split("\\R", -1).length;
        boolean truncated = content.length() > MAX_READ_CHARS;
        String returnedContent = truncated ? content.substring(0, MAX_READ_CHARS) : content;
        return new FileContent(relPath, returnedContent, sizeBytes, lineCount, truncated);
    }

    @Tool(
            name = "find_symbol",
            description = "Find declarations of a class, interface, record, enum, method, function, or variable in the workspace."
    )
    public SymbolSearchResult findSymbol(
            @ToolParam(required = true, description = "Name (or partial name) of the symbol to locate.")
            String symbolName,
            @ToolParam(required = false, description = "Optional symbol kind filter: class, interface, method, function, variable, or any.")
            String kind,
            @ToolParam(required = false, description = "Maximum matches to return (default 30, max 100).")
            Integer maxResults) {
        if (symbolName == null || symbolName.isBlank()) {
            throw new IllegalArgumentException("Symbol name cannot be empty.");
        }
        String query = symbolName.trim();
        String requestedKind = (kind == null || kind.isBlank()) ? "any" : kind.trim().toLowerCase(Locale.ROOT);
        int limit = clamp(maxResults, DEFAULT_SEARCH_RESULTS, 1, MAX_SEARCH_RESULTS);
        PipelineEventBus.emitTool("find_symbol", query + ("any".equals(requestedKind) ? "" : " (" + requestedKind + ")"));

        String quoted = Pattern.quote(query);
        Pattern typePattern = Pattern.compile(
                "\\b(class|interface|record|enum|struct|type)\\s+(\\w*" + quoted + "\\w*)\\b",
                Pattern.CASE_INSENSITIVE);
        Pattern methodOrFuncPattern = Pattern.compile(
                "\\b(?:def|func|fn|function)\\s+(\\w*" + quoted + "\\w*)\\s*[\\(<]?"
                        + "|(?:public|protected|private|static|final|abstract|synchronized|async|override|\\s)+[\\w<>\\[\\],.?\\s]+\\s+(\\w*" + quoted + "\\w*)\\s*\\([^;]*$",
                Pattern.CASE_INSENSITIVE);
        Pattern jsArrowFuncPattern = Pattern.compile(
                "\\b(?:const|let|var)\\s+(\\w*" + quoted + "\\w*)\\s*=\\s*(?:async\\s*)?(?:\\([^)]*\\)|\\w+)\\s*=>",
                Pattern.CASE_INSENSITIVE);
        Pattern variablePattern = Pattern.compile(
                "\\b(?:const|let|var)\\s+(\\w*" + quoted + "\\w*)\\s*[:=]"
                        + "|\\b(?:private|protected|public|static|final)\\s+[\\w<>\\[\\],.?]+\\s+(\\w*" + quoted + "\\w*)\\s*[=;]",
                Pattern.CASE_INSENSITIVE);

        List<ScoredSymbol> found = new ArrayList<>();
        for (Path file : listTextFiles(workspaceRoot)) {
            List<String> lines = readLinesIfText(file);
            if (lines == null) {
                continue;
            }
            String relPath = toRelativePosix(file);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                String trimmed = line.trim();
                if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("#")) {
                    continue;
                }

                Matcher typeMatcher = typePattern.matcher(line);
                if (typeMatcher.find()) {
                    String matchedKind = normalizeTypeKind(typeMatcher.group(1));
                    String matchedName = typeMatcher.group(2);
                    if (kindMatches(requestedKind, matchedKind)) {
                        found.add(new ScoredSymbol(
                                new SymbolMatch(relPath, i + 1, matchedKind, matchedName, truncateLine(line)),
                                exactMatchBonus(matchedName, query) + 3));
                        continue;
                    }
                }

                Matcher jsFnMatcher = jsArrowFuncPattern.matcher(line);
                if (jsFnMatcher.find() && kindMatches(requestedKind, "function")) {
                    String matchedName = jsFnMatcher.group(1);
                    found.add(new ScoredSymbol(
                            new SymbolMatch(relPath, i + 1, "function", matchedName, truncateLine(line)),
                            exactMatchBonus(matchedName, query) + 2));
                    continue;
                }

                Matcher methodMatcher = methodOrFuncPattern.matcher(line);
                if (methodMatcher.find()) {
                    String matchedName = methodMatcher.group(1) != null ? methodMatcher.group(1) : methodMatcher.group(2);
                    String matchedKind = methodMatcher.group(1) != null ? "function" : "method";
                    if (matchedName != null && !isControlKeyword(matchedName) && kindMatches(requestedKind, matchedKind)) {
                        found.add(new ScoredSymbol(
                                new SymbolMatch(relPath, i + 1, matchedKind, matchedName, truncateLine(line)),
                                exactMatchBonus(matchedName, query) + 2));
                        continue;
                    }
                }

                Matcher varMatcher = variablePattern.matcher(line);
                if (varMatcher.find() && kindMatches(requestedKind, "variable")) {
                    String matchedName = varMatcher.group(1) != null ? varMatcher.group(1) : varMatcher.group(2);
                    if (matchedName != null) {
                        found.add(new ScoredSymbol(
                                new SymbolMatch(relPath, i + 1, "variable", matchedName, truncateLine(line)),
                                exactMatchBonus(matchedName, query) + 1));
                    }
                }
            }
        }

        found.sort(Comparator.comparingInt(ScoredSymbol::score).reversed()
                .thenComparing(s -> s.match().path())
                .thenComparingInt(s -> s.match().lineNumber()));

        boolean truncated = found.size() > limit;
        List<SymbolMatch> results = found.stream().limit(limit).map(ScoredSymbol::match).toList();
        return new SymbolSearchResult(query, requestedKind, results, found.size(), truncated);
    }

    @Tool(
            name = "get_file_dependencies",
            description = "Analyze a file's imports and find related internal repository files, external dependencies, and reverse dependents."
    )
    public FileDependencies getFileDependencies(
            @ToolParam(required = true, description = "Relative file path from the workspace root.")
            String path) {
        Path file = resolveSafeFile(path);
        String relPath = toRelativePosix(file);
        PipelineEventBus.emitTool("get_file_dependencies", relPath);
        List<String> lines = readLinesIfText(file);
        if (lines == null) {
            throw new IllegalArgumentException("File cannot be analyzed as UTF-8 text: " + relPath);
        }

        List<Path> allFiles = listTextFiles(workspaceRoot);
        Set<String> allRelPaths = new LinkedHashSet<>();
        for (Path candidate : allFiles) {
            allRelPaths.add(toRelativePosix(candidate));
        }

        Set<String> rawImports = extractImports(relPath, lines);
        Set<String> internalDeps = new LinkedHashSet<>();
        Set<String> externalDeps = new LinkedHashSet<>();

        for (String imp : rawImports) {
            String resolved = resolveImportToRepoFile(relPath, imp, allRelPaths);
            if (resolved != null) {
                if (!resolved.equals(relPath)) {
                    internalDeps.add(resolved);
                }
            } else {
                externalDeps.add(imp);
            }
        }

        String packageName = extractJavaPackage(lines);
        String baseName = extractBaseName(relPath);
        String fqName = packageName != null ? packageName + "." + baseName : null;

        Set<String> dependents = new LinkedHashSet<>();
        for (Path candidate : allFiles) {
            String candidateRel = toRelativePosix(candidate);
            if (candidateRel.equals(relPath)) {
                continue;
            }
            List<String> candidateLines = readLinesIfText(candidate);
            if (candidateLines == null) {
                continue;
            }
            Set<String> candidateImports = extractImports(candidateRel, candidateLines);
            boolean importsThis = false;
            for (String candidateImp : candidateImports) {
                String resolved = resolveImportToRepoFile(candidateRel, candidateImp, allRelPaths);
                if (relPath.equals(resolved) || (fqName != null && candidateImp.equals(fqName))) {
                    importsThis = true;
                    break;
                }
            }
            if (!importsThis && isSamePackageJavaUsage(relPath, candidateRel, packageName, candidateLines, baseName)) {
                importsThis = true;
            }
            if (importsThis) {
                dependents.add(candidateRel);
                if (dependents.size() >= MAX_DEPENDENTS) {
                    break;
                }
            }
        }

        return new FileDependencies(
                relPath,
                List.copyOf(rawImports),
                List.copyOf(internalDeps),
                List.copyOf(externalDeps),
                List.copyOf(dependents));
    }

    @Tool(
            name = "search_references",
            description = "Find all places across the workspace where a class, interface, method, or variable name is referenced."
    )
    public ReferenceSearchResult searchReferences(
            @ToolParam(required = true, description = "Exact symbol name (class, method, interface, or variable) to search references for.")
            String symbolName,
            @ToolParam(required = false, description = "Optional relative subdirectory path to limit the search.")
            String subPath,
            @ToolParam(required = false, description = "Maximum references to return (default 50, max 150).")
            Integer maxResults) {
        if (symbolName == null || symbolName.isBlank()) {
            throw new IllegalArgumentException("Symbol name cannot be empty.");
        }
        String symbol = symbolName.trim();
        Path startDir = resolveSafeDirectory(subPath);
        int limit = clamp(maxResults, DEFAULT_REF_RESULTS, 1, MAX_REF_RESULTS);
        PipelineEventBus.emitTool("search_references", symbol);

        Pattern refPattern = Pattern.compile("\\b" + Pattern.quote(symbol) + "\\b");
        Pattern declPattern = Pattern.compile(
                "\\b(?:class|interface|record|enum|struct|type|def|func|fn|function)\\s+" + Pattern.quote(symbol) + "\\b");

        List<ReferenceMatch> references = new ArrayList<>();
        int totalFound = 0;

        for (Path file : listTextFiles(startDir)) {
            List<String> lines = readLinesIfText(file);
            if (lines == null) {
                continue;
            }
            String relPath = toRelativePosix(file);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (refPattern.matcher(line).find()) {
                    totalFound++;
                    if (references.size() < limit) {
                        boolean isDeclaration = declPattern.matcher(line).find();
                        references.add(new ReferenceMatch(relPath, i + 1, truncateLine(line), isDeclaration));
                    }
                }
            }
        }

        return new ReferenceSearchResult(symbol, references, totalFound, totalFound > references.size());
    }

    private Path resolveSafeDirectory(String subPath) {
        if (subPath == null || subPath.isBlank() || subPath.trim().equals(".")) {
            return workspaceRoot;
        }
        Path resolved = resolveSafePath(subPath);
        if (!Files.isDirectory(resolved)) {
            throw new IllegalArgumentException("Directory does not exist in workspace: " + subPath);
        }
        return resolved;
    }

    private Path resolveSafeFile(String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("File path cannot be empty.");
        }
        Path resolved = resolveSafePath(path);
        if (!Files.isRegularFile(resolved)) {
            throw new IllegalArgumentException("File does not exist in workspace: " + path);
        }
        return resolved;
    }

    private Path resolveSafePath(String relativePath) {
        String normalizedInput = relativePath.trim().replace('\\', '/');
        if (normalizedInput.startsWith("/") || normalizedInput.matches("^[A-Za-z]:.*") || normalizedInput.contains("..")) {
            throw new IllegalArgumentException("Unsafe workspace path: " + relativePath);
        }
        Path candidate = workspaceRoot.resolve(normalizedInput).normalize();
        if (!candidate.startsWith(workspaceRoot)) {
            throw new IllegalArgumentException("Path escapes workspace root: " + relativePath);
        }
        if (Files.exists(candidate)) {
            try {
                Path realCandidate = candidate.toRealPath();
                if (!realCandidate.startsWith(realWorkspaceRoot)) {
                    throw new IllegalArgumentException("Path escapes workspace root via symlink: " + relativePath);
                }
            } catch (IOException ex) {
                throw new IllegalArgumentException("Unable to access path: " + relativePath);
            }
        }
        return candidate;
    }

    private List<Path> listTextFiles(Path startDir) {
        List<Path> files = new ArrayList<>();
        try {
            Files.walkFileTree(startDir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(startDir) && IGNORED_DIRS.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (files.size() >= MAX_SCANNED_FILES) {
                        return FileVisitResult.TERMINATE;
                    }
                    if (!attrs.isRegularFile() || attrs.size() > MAX_TEXT_FILE_BYTES) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (isBinaryExtension(file.getFileName().toString())) {
                        return FileVisitResult.CONTINUE;
                    }
                    files.add(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to scan workspace files.", ex);
        }
        files.sort(Comparator.comparing(this::toRelativePosix));
        return files;
    }

    private List<String> readLinesIfText(Path file) {
        String content = readUtf8Text(file);
        if (content == null) {
            return null;
        }
        return content.isEmpty() ? List.of() : List.of(content.split("\\R", -1));
    }

    private String readUtf8Text(Path file) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            for (int i = 0; i < Math.min(bytes.length, 1024); i++) {
                if (bytes[i] == 0) {
                    return null;
                }
            }
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException ex) {
            return null;
        } catch (IOException ex) {
            return null;
        }
    }

    private String toRelativePosix(Path path) {
        return workspaceRoot.relativize(path).toString().replace('\\', '/');
    }

    private static List<String> tokenizeQuery(String lowerQuery) {
        String[] parts = lowerQuery.split("[^a-z0-9_]+");
        List<String> tokens = new ArrayList<>();
        for (String part : parts) {
            if (part.length() >= 2 && !STOP_WORDS.contains(part) && !tokens.contains(part)) {
                tokens.add(part);
            }
        }
        return tokens;
    }

    private static int scoreLine(String lowerLine, String lowerQuery, List<String> terms) {
        int score = 0;
        if (lowerLine.contains(lowerQuery)) {
            score += 10;
        }
        int matchedTerms = 0;
        for (String term : terms) {
            if (lowerLine.contains(term)) {
                matchedTerms++;
                score += 2;
            }
        }
        if (terms.size() > 1 && matchedTerms == terms.size()) {
            score += 4;
        }
        return score;
    }

    private static Set<String> extractImports(String relPath, List<String> lines) {
        String lower = relPath.toLowerCase(Locale.ROOT);
        Set<String> imports = new LinkedHashSet<>();

        if (lower.endsWith(".java") || lower.endsWith(".kt") || lower.endsWith(".kts")) {
            for (String line : lines) {
                Matcher matcher = JAVA_IMPORT_PATTERN.matcher(line);
                if (matcher.find()) {
                    imports.add(matcher.group(1));
                }
            }
            return imports;
        }

        if (lower.endsWith(".js") || lower.endsWith(".jsx") || lower.endsWith(".ts")
                || lower.endsWith(".tsx") || lower.endsWith(".mjs") || lower.endsWith(".cjs")) {
            for (String line : lines) {
                Matcher matcher = JS_IMPORT_EXPORT_PATTERN.matcher(line);
                while (matcher.find()) {
                    String spec = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
                    if (spec != null && !spec.isBlank()) {
                        imports.add(spec);
                    }
                }
            }
            return imports;
        }

        if (lower.endsWith(".py")) {
            for (String line : lines) {
                Matcher fromMatcher = PYTHON_FROM_IMPORT_PATTERN.matcher(line);
                if (fromMatcher.find()) {
                    imports.add(fromMatcher.group(1));
                    continue;
                }
                Matcher importMatcher = PYTHON_IMPORT_PATTERN.matcher(line);
                if (importMatcher.find()) {
                    for (String part : importMatcher.group(1).split(",")) {
                        String cleaned = part.trim().split("\\s+as\\s+")[0].trim();
                        if (!cleaned.isEmpty()) {
                            imports.add(cleaned);
                        }
                    }
                }
            }
            return imports;
        }

        if (lower.endsWith(".go")) {
            boolean inImportBlock = false;
            for (String line : lines) {
                String trimmed = line.trim();
                if (trimmed.startsWith("import (")) {
                    inImportBlock = true;
                    continue;
                }
                if (inImportBlock && trimmed.startsWith(")")) {
                    inImportBlock = false;
                    continue;
                }
                if (inImportBlock || trimmed.startsWith("import \"")) {
                    Matcher matcher = GO_IMPORT_PATTERN.matcher(line);
                    if (matcher.find()) {
                        imports.add(matcher.group(1));
                    }
                }
            }
        }
        return imports;
    }

    private String resolveImportToRepoFile(String sourceRelPath, String imp, Set<String> allRelPaths) {
        String lowerSource = sourceRelPath.toLowerCase(Locale.ROOT);

        if (lowerSource.endsWith(".java") || lowerSource.endsWith(".kt")) {
            String pathSuffix = imp.replace('.', '/');
            for (String ext : List.of(".java", ".kt")) {
                String suffix = "/" + pathSuffix + ext;
                for (String candidate : allRelPaths) {
                    if (candidate.endsWith(suffix) || candidate.equals(pathSuffix + ext)) {
                        return candidate;
                    }
                }
            }
            // Handle static member imports (e.g., com.foo.Bar.helper -> com/foo/Bar.java)
            int lastDot = imp.lastIndexOf('.');
            if (lastDot > 0) {
                String parentSuffix = imp.substring(0, lastDot).replace('.', '/');
                for (String ext : List.of(".java", ".kt")) {
                    for (String candidate : allRelPaths) {
                        if (candidate.endsWith("/" + parentSuffix + ext) || candidate.equals(parentSuffix + ext)) {
                            return candidate;
                        }
                    }
                }
            }
            return null;
        }

        if (imp.startsWith("./") || imp.startsWith("../")) {
            Path sourceDir = workspaceRoot.resolve(sourceRelPath).getParent();
            if (sourceDir != null) {
                Path targetBase = sourceDir.resolve(imp).normalize();
                if (targetBase.startsWith(workspaceRoot)) {
                    String baseRel = toRelativePosix(targetBase);
                    for (String ext : JS_RESOLVE_EXTENSIONS) {
                        String candidate = baseRel + ext;
                        if (allRelPaths.contains(candidate)) {
                            return candidate;
                        }
                    }
                }
            }
            return null;
        }

        if (lowerSource.endsWith(".py")) {
            String pyPath = imp.replace('.', '/');
            for (String candidate : allRelPaths) {
                if (candidate.equals(pyPath + ".py") || candidate.endsWith("/" + pyPath + ".py")
                        || candidate.equals(pyPath + "/__init__.py") || candidate.endsWith("/" + pyPath + "/__init__.py")) {
                    return candidate;
                }
            }
        }

        return null;
    }

    private static boolean isSamePackageJavaUsage(
            String targetRelPath,
            String candidateRelPath,
            String targetPackage,
            List<String> candidateLines,
            String targetBaseName) {
        if (targetPackage == null || targetBaseName.isBlank()) {
            return false;
        }
        if (!targetRelPath.endsWith(".java") || !candidateRelPath.endsWith(".java")) {
            return false;
        }
        String candidatePackage = extractJavaPackage(candidateLines);
        if (!targetPackage.equals(candidatePackage)) {
            return false;
        }
        Pattern usage = Pattern.compile("\\b" + Pattern.quote(targetBaseName) + "\\b");
        for (String line : candidateLines) {
            if (usage.matcher(line).find()) {
                return true;
            }
        }
        return false;
    }

    private static String extractJavaPackage(List<String> lines) {
        for (String line : lines) {
            Matcher matcher = JAVA_PACKAGE_PATTERN.matcher(line);
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        return null;
    }

    private static String extractBaseName(String relPath) {
        int slash = relPath.lastIndexOf('/');
        String fileName = slash >= 0 ? relPath.substring(slash + 1) : relPath;
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private static boolean isBinaryExtension(String fileName) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        return dot >= 0 && BINARY_EXTENSIONS.contains(lower.substring(dot));
    }

    private static String normalizeTypeKind(String rawKind) {
        return switch (rawKind.toLowerCase(Locale.ROOT)) {
            case "interface" -> "interface";
            case "record", "enum", "struct", "type", "class" -> "class";
            default -> rawKind.toLowerCase(Locale.ROOT);
        };
    }

    private static boolean kindMatches(String requestedKind, String actualKind) {
        if ("any".equals(requestedKind) || "all".equals(requestedKind)) {
            return true;
        }
        if ("method".equals(requestedKind) || "function".equals(requestedKind)) {
            return "method".equals(actualKind) || "function".equals(actualKind);
        }
        return requestedKind.equals(actualKind);
    }

    private static int exactMatchBonus(String matchedName, String query) {
        if (matchedName.equals(query)) {
            return 10;
        }
        if (matchedName.equalsIgnoreCase(query)) {
            return 7;
        }
        return 0;
    }

    private static boolean isControlKeyword(String identifier) {
        return Set.of("if", "for", "while", "switch", "catch", "try", "return", "throw", "new", "super", "this")
                .contains(identifier.toLowerCase(Locale.ROOT));
    }

    private static String truncateLine(String line) {
        String trimmed = line.strip();
        if (trimmed.length() <= MAX_LINE_PREVIEW_CHARS) {
            return trimmed;
        }
        return trimmed.substring(0, MAX_LINE_PREVIEW_CHARS) + "...";
    }

    private static int clamp(Integer value, int defaultValue, int min, int max) {
        if (value == null) {
            return defaultValue;
        }
        return Math.max(min, Math.min(max, value));
    }

    private record ScoredSymbol(SymbolMatch match, int score) {
    }

    public record RepositoryStructure(String root, List<String> entries, boolean truncated) {
    }

    public record CodeMatch(String path, int lineNumber, String line, int score) {
    }

    public record CodeSearchResult(String query, List<CodeMatch> matches, int totalFound, boolean truncated) {
    }

    public record FileContent(String path, String content, long sizeBytes, int lineCount, boolean truncated) {
    }

    public record SymbolMatch(String path, int lineNumber, String kind, String name, String signature) {
    }

    public record SymbolSearchResult(
            String symbolName, String kind, List<SymbolMatch> matches, int totalFound, boolean truncated) {
    }

    public record FileDependencies(
            String path,
            List<String> imports,
            List<String> internalDependencies,
            List<String> externalDependencies,
            List<String> dependents) {
    }

    public record ReferenceMatch(String path, int lineNumber, String line, boolean isDeclaration) {
    }

    public record ReferenceSearchResult(
            String symbolName, List<ReferenceMatch> references, int totalFound, boolean truncated) {
    }
}
