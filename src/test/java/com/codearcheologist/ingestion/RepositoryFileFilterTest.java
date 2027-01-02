package com.codearcheologist.ingestion;

import com.codearcheologist.model.IngestionWarningCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RepositoryFileFilterTest {

    private final RepositoryFileFilter filter = new RepositoryFileFilter(1500, 524_288);

    @ParameterizedTest
    @ValueSource(ints = {0, -1, -100})
    void rejectsNonPositiveMaxFiles(int maxFiles) {
        assertThatThrownBy(() -> new RepositoryFileFilter(maxFiles, 524_288))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-files");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, -100})
    void rejectsNonPositiveMaxFileBytes(int maxFileBytes) {
        assertThatThrownBy(() -> new RepositoryFileFilter(1500, maxFileBytes))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-file-bytes");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            ".git/config",
            "node_modules/lodash/index.js",
            "frontend/node_modules/react/index.js",
            "dist/bundle.js",
            "build/generated/App.java",
            "target/classes/Main.java",
            "out/app.js",
            ".next/server/page.js",
            "vendor/lib/util.go",
            "app/__pycache__/main.py",
            ".venv/lib/site.py",
            "coverage/lcov.json"
    })
    void excludesIgnoredDirectories(String path) {
        assertThat(filter.isInExcludedDirectory(path)).isTrue();
        assertThat(filter.isPathEligible(path)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "package-lock.json",
            "frontend/package-lock.json",
            "pnpm-lock.yaml",
            "yarn.lock",
            "poetry.lock",
            "Cargo.lock",
            "go.sum"
    })
    void excludesLockfiles(String path) {
        assertThat(filter.isLockfile(path)).isTrue();
        assertThat(filter.isPathEligible(path)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "public/app.min.js",
            "public/styles.min.css",
            "dist/app.js.map",
            "src/index.js.map"
    })
    void excludesMinifiedAndSourceMapFiles(String path) {
        assertThat(filter.isMinifiedOrMap(path)).isTrue();
        assertThat(filter.isPathEligible(path)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "src/main/java/com/app/Main.java",
            "frontend/src/App.tsx",
            "frontend/src/util.mjs",
            "frontend/src/config.cjs",
            "scripts/deploy.sh",
            "Dockerfile",
            "requirements.txt",
            "go.mod",
            "pyproject.toml",
            "build.gradle.kts",
            "README.md",
            "src/main/resources/application.properties",
            "db/migration/V1__init.sql"
    })
    void retainsSupportedSourceAndConfigFiles(String path) {
        assertThat(filter.isPathEligible(path)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "images/logo.png",
            "assets/font.woff2",
            "archive.zip",
            "LICENSE",
            "notes.bin",
            "out"
    })
    void skipsUnsupportedFiles(String path) {
        assertThat(filter.isPathEligible(path)).isFalse();
    }

    @Test
    void detectsBinaryNullByteWithinFirst8KbOnly() {
        byte[] text = "public class Hello {}\n".getBytes();
        assertThat(filter.isBinary(text, text.length)).isFalse();

        byte[] nullAtStart = new byte[16];
        Arrays.fill(nullAtStart, (byte) 'a');
        nullAtStart[5] = 0;
        assertThat(filter.isBinary(nullAtStart, nullAtStart.length)).isTrue();

        byte[] nullAtBoundary = new byte[RepositoryFileFilter.BINARY_CHECK_BYTES];
        Arrays.fill(nullAtBoundary, (byte) 'a');
        nullAtBoundary[RepositoryFileFilter.BINARY_CHECK_BYTES - 1] = 0;
        assertThat(filter.isBinary(nullAtBoundary, nullAtBoundary.length)).isTrue();

        byte[] nullAfter8Kb = new byte[RepositoryFileFilter.BINARY_CHECK_BYTES + 100];
        Arrays.fill(nullAfter8Kb, (byte) 'a');
        nullAfter8Kb[RepositoryFileFilter.BINARY_CHECK_BYTES] = 0;
        assertThat(filter.isBinary(nullAfter8Kb, nullAfter8Kb.length)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "src/test/java/com/app/Helper.java",
            "backend/src/test/java/com/app/OrderService.java",
            "src/components/__tests__/Button.tsx",
            "src/components/Button.test.tsx",
            "src/components/Button.spec.ts",
            "tests/api.py",
            "pkg/test_auth.py",
            "pkg/auth_test.py",
            "pkg/server_test.go",
            "src/main/java/com/app/OrderServiceTest.java",
            "src/main/java/com/app/AppTests.java",
            "src/main/java/com/app/ApiIT.java"
    })
    void tagsStandardTestPathsAndNames(String path) {
        assertThat(filter.isTestFile(path)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "src/main/java/com/app/Contest.java",
            "src/main/java/com/app/Latest.java",
            "src/main/java/com/app/UserService.java",
            "src/components/Button.tsx",
            "docs/testing.md",
            "src/main/resources/application.properties"
    })
    void doesNotMisclassifyProductionFilesAsTests(String path) {
        assertThat(filter.isTestFile(path)).isFalse();
    }

    @Test
    void appliesDeterministicPrioritySortAndFileCapWarning() {
        RepositoryFileFilter cappedFilter = new RepositoryFileFilter(3, 524_288);

        List<ExtractedFile> input = List.of(
                stubFile("src/test/java/com/app/AppTest.java", true),
                stubFile("src/main/java/com/app/service/OrderService.java", false),
                stubFile("src/main/java/com/app/controller/OrderController.java", false),
                stubFile("docs/notes.md", false),
                stubFile("README.md", false)
        );

        RepositoryFileFilter.CapResult result = cappedFilter.applyFileCap(input);

        assertThat(result.truncated()).isTrue();
        assertThat(result.droppedCount()).isEqualTo(2);
        assertThat(result.files())
                .extracting(ExtractedFile::path)
                .containsExactly(
                        "README.md",
                        "src/main/java/com/app/controller/OrderController.java",
                        "src/main/java/com/app/service/OrderService.java"
                );
        assertThat(result.warning()).isNotNull();
        assertThat(result.warning().filePath()).isNull();
        assertThat(result.warning().code()).isEqualTo(IngestionWarningCode.FILE_CAP_REACHED);
        assertThat(result.warning().message()).contains("3").contains("5");
    }

    @Test
    void sortsNonTestBeforeTestWithoutTruncatingWhenUnderCap() {
        RepositoryFileFilter cappedFilter = new RepositoryFileFilter(10, 524_288);

        List<ExtractedFile> input = List.of(
                stubFile("src/test/java/AppTest.java", true),
                stubFile("z/notes.md", false),
                stubFile("a/notes.md", false),
                stubFile("README.md", false)
        );

        RepositoryFileFilter.CapResult result = cappedFilter.applyFileCap(input);

        assertThat(result.truncated()).isFalse();
        assertThat(result.droppedCount()).isZero();
        assertThat(result.warning()).isNull();
        assertThat(result.files())
                .extracting(ExtractedFile::path)
                .containsExactly(
                        "README.md",
                        "a/notes.md",
                        "z/notes.md",
                        "src/test/java/AppTest.java"
                );
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "my_node_modules/index.js",
            "src/builder.java",
            "src/distributed/Service.java",
            "src/outgoing/Client.java",
            "src/targets/Config.java",
            "src/vendors/Adapter.java"
    })
    void doesNotFalselyExcludeNamesContainingIgnoredDirectorySubstrings(String path) {
        assertThat(filter.isInExcludedDirectory(path)).isFalse();
        assertThat(filter.isPathEligible(path)).isTrue();
    }

    @Test
    void doesNotMisprioritizeJavaAppPackagesOrMaskConfigBehindSrc() {
        assertThat(filter.priorityBucket("src/main/java/com/app/controller/OrderController.java")).isEqualTo(1);
        assertThat(filter.priorityBucket("src/app/page.tsx")).isEqualTo(1);
        assertThat(filter.priorityBucket("app/layout.tsx")).isEqualTo(1);
        assertThat(filter.priorityBucket("src/main/java/com/app/service/OrderService.java")).isEqualTo(2);
        assertThat(filter.priorityBucket("src/main/java/com/app/config/DbConfig.java")).isEqualTo(3);
        assertThat(filter.priorityBucket("src/main/java/com/app/util/Helper.java")).isEqualTo(4);
    }

    private static ExtractedFile stubFile(String path, boolean isTest) {
        return new ExtractedFile(path, "content", 7, 1, "0".repeat(64), isTest);
    }
}
