package com.codearcheologist.ingestion;

import com.codearcheologist.model.IngestionWarningCode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Applies repository ingestion filtering rules, binary detection, test-file tagging,
 * and deterministic file-cap truncation.
 */
@Component
public class RepositoryFileFilter {

    public static final int BINARY_CHECK_BYTES = 8192;

    private static final Set<String> EXCLUDED_DIRECTORIES = Set.of(
            ".git",
            "node_modules",
            "dist",
            "build",
            "target",
            "out",
            ".next",
            "vendor",
            "__pycache__",
            ".venv",
            "coverage"
    );

    private static final Set<String> LOCKFILES = Set.of(
            "package-lock.json",
            "pnpm-lock.yaml",
            "yarn.lock",
            "poetry.lock",
            "cargo.lock",
            "go.sum"
    );

    private static final Set<String> SUPPORTED_EXTENSIONS = Set.of(
            ".java",
            ".js",
            ".jsx",
            ".mjs",
            ".cjs",
            ".ts",
            ".tsx",
            ".py",
            ".go",
            ".html",
            ".css",
            ".xml",
            ".json",
            ".yml",
            ".yaml",
            ".md",
            ".properties",
            ".sql",
            ".toml",
            ".gradle",
            ".kts",
            ".sh"
    );

    private static final Set<String> SUPPORTED_SPECIAL_FILENAMES = Set.of(
            "dockerfile",
            "requirements.txt",
            "go.mod"
    );

    private static final Set<String> ENTRY_AND_CONFIG_FILENAMES = Set.of(
            "readme.md",
            "pom.xml",
            "build.gradle",
            "build.gradle.kts",
            "settings.gradle",
            "settings.gradle.kts",
            "package.json",
            "pyproject.toml",
            "requirements.txt",
            "go.mod",
            "dockerfile",
            "docker-compose.yml",
            "docker-compose.yaml",
            "application.properties",
            "application.yml",
            "application.yaml",
            "main.py",
            "app.py",
            "main.go",
            "index.ts",
            "index.tsx",
            "index.js",
            "index.jsx",
            "app.ts",
            "app.tsx",
            "app.js",
            "app.jsx"
    );

    private static final Set<String> SOURCE_EXTENSIONS = Set.of(
            ".java",
            ".ts",
            ".tsx",
            ".js",
            ".jsx",
            ".mjs",
            ".cjs",
            ".py",
            ".go",
            ".sql"
    );

    private final int maxFiles;
    private final int maxFileBytes;

    public RepositoryFileFilter(
            @Value("${ingestion.max-files:1500}") int maxFiles,
            @Value("${ingestion.max-file-bytes:524288}") int maxFileBytes
    ) {
        if (maxFiles <= 0) {
            throw new IllegalArgumentException("ingestion.max-files must be positive.");
        }
        if (maxFileBytes <= 0) {
            throw new IllegalArgumentException("ingestion.max-file-bytes must be positive.");
        }
        this.maxFiles = maxFiles;
        this.maxFileBytes = maxFileBytes;
    }

    public int getMaxFiles() {
        return maxFiles;
    }

    public int getMaxFileBytes() {
        return maxFileBytes;
    }

    /**
     * Checks whether a repo-relative POSIX path is eligible for extraction
     * before reading file contents (excludes build/vendor dirs, lockfiles, minified bundles,
     * and unsupported file types).
     */
    public boolean isPathEligible(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String normalized = normalizePath(path);
        if (normalized.isEmpty() || normalized.endsWith("/")) {
            return false;
        }
        return !isInExcludedDirectory(normalized)
                && !isLockfile(normalized)
                && !isMinifiedOrMap(normalized)
                && isSupportedFile(normalized);
    }

    public boolean isInExcludedDirectory(String path) {
        String[] segments = normalizePath(path).toLowerCase(Locale.ROOT).split("/");
        // Check directory segments only (all segments except the final filename).
        for (int i = 0; i < segments.length - 1; i++) {
            if (EXCLUDED_DIRECTORIES.contains(segments[i])) {
                return true;
            }
        }
        return false;
    }

    public boolean isLockfile(String path) {
        String fileName = extractFileName(path).toLowerCase(Locale.ROOT);
        return LOCKFILES.contains(fileName);
    }

    public boolean isMinifiedOrMap(String path) {
        String fileName = extractFileName(path).toLowerCase(Locale.ROOT);
        return fileName.endsWith(".min.js")
                || fileName.endsWith(".min.css")
                || fileName.endsWith(".map");
    }

    public boolean isSupportedFile(String path) {
        String fileName = extractFileName(path).toLowerCase(Locale.ROOT);
        if (SUPPORTED_SPECIAL_FILENAMES.contains(fileName)) {
            return true;
        }
        int dotIndex = fileName.lastIndexOf('.');
        if (dotIndex < 0) {
            return false;
        }
        return SUPPORTED_EXTENSIONS.contains(fileName.substring(dotIndex));
    }

    /**
     * Detects binary content by scanning for a null byte ({@code 0x00}) within the first 8 KB.
     */
    public boolean isBinary(byte[] bytes, int length) {
        if (bytes == null || length <= 0) {
            return false;
        }
        int limit = Math.min(Math.min(bytes.length, length), BINARY_CHECK_BYTES);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * Classifies whether a repo-relative path represents a test file.
     */
    public boolean isTestFile(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String normalized = normalizePath(path);
        String lower = normalized.toLowerCase(Locale.ROOT);

        if (lower.startsWith("src/test/") || lower.contains("/src/test/")) {
            return true;
        }

        String[] segments = lower.split("/");
        for (int i = 0; i < segments.length - 1; i++) {
            if ("__tests__".equals(segments[i]) || "tests".equals(segments[i])) {
                return true;
            }
        }

        String originalFileName = extractFileName(normalized);
        String lowerFileName = originalFileName.toLowerCase(Locale.ROOT);

        if (lowerFileName.contains(".test.") || lowerFileName.contains(".spec.")) {
            return true;
        }

        if (lowerFileName.startsWith("test_") && lowerFileName.endsWith(".py")) {
            return true;
        }

        if (lowerFileName.endsWith("_test.py") || lowerFileName.endsWith("_test.go")) {
            return true;
        }

        return originalFileName.endsWith("Test.java")
                || originalFileName.endsWith("Tests.java")
                || originalFileName.endsWith("IT.java");
    }

    /**
     * Deterministically sorts eligible files (non-test before test, entry/config/source priority,
     * then path) and truncates to {@code maxFiles} with a {@link IngestionWarningCode#FILE_CAP_REACHED}
     * warning when truncated.
     */
    public CapResult applyFileCap(List<ExtractedFile> files) {
        List<ExtractedFile> sorted = files.stream()
                .sorted((a, b) -> comparePriority(a.path(), a.isTest(), b.path(), b.isTest()))
                .toList();

        if (sorted.size() <= maxFiles) {
            return new CapResult(sorted, 0, false, null);
        }

        List<ExtractedFile> retained = List.copyOf(sorted.subList(0, maxFiles));
        int dropped = sorted.size() - maxFiles;
        ExtractionWarning warning = new ExtractionWarning(
                null,
                IngestionWarningCode.FILE_CAP_REACHED,
                "Repository exceeded the max file cap (" + maxFiles + "); retained "
                        + maxFiles + " of " + sorted.size() + " eligible files."
        );
        return new CapResult(retained, dropped, true, warning);
    }

    /**
     * Comparator implementing deterministic ingestion priority order:
     * non-test before test, entry/config/source priority bucket, then POSIX path.
     */
    public int comparePriority(String pathA, boolean isTestA, String pathB, boolean isTestB) {
        int testOrder = Boolean.compare(isTestA, isTestB);
        if (testOrder != 0) {
            return testOrder;
        }
        int bucketOrder = Integer.compare(priorityBucket(pathA), priorityBucket(pathB));
        if (bucketOrder != 0) {
            return bucketOrder;
        }
        return pathA.compareTo(pathB);
    }

    int priorityBucket(String path) {
        String lower = normalizePath(path).toLowerCase(Locale.ROOT);
        String fileName = extractFileName(lower);

        if (ENTRY_AND_CONFIG_FILENAMES.contains(fileName) || fileName.endsWith("application.java")) {
            return 0;
        }

        if (containsAnyDirectory(lower, "/controller/", "/controllers/", "/route/", "/routes/",
                "/api/", "/handler/", "/handlers/", "/endpoint/", "/endpoints/", "/pages/")
                || lower.startsWith("app/")
                || lower.startsWith("src/app/")) {
            return 1;
        }

        if (containsAnyDirectory(lower, "/service/", "/services/", "/domain/", "/model/", "/models/",
                "/entity/", "/entities/", "/repository/", "/repositories/", "/dao/", "/usecase/",
                "/core/")) {
            return 2;
        }

        if (containsAnyDirectory(lower, "/config/", "/configuration/", "/security/", "/infra/",
                "/migration/", "/db/")) {
            return 3;
        }

        int dotIndex = fileName.lastIndexOf('.');
        if (dotIndex >= 0 && SOURCE_EXTENSIONS.contains(fileName.substring(dotIndex))) {
            return 4;
        }

        return 5;
    }

    private static boolean containsAnyDirectory(String lowerPath, String... tokens) {
        String wrapped = "/" + lowerPath;
        for (String token : tokens) {
            if (wrapped.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizePath(String path) {
        String result = path.replace('\\', '/');
        while (result.startsWith("/")) {
            result = result.substring(1);
        }
        return result;
    }

    private static String extractFileName(String path) {
        String normalized = normalizePath(path);
        int lastSlash = normalized.lastIndexOf('/');
        return lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized;
    }

    public record CapResult(
            List<ExtractedFile> files,
            int droppedCount,
            boolean truncated,
            ExtractionWarning warning
    ) {
    }
}
