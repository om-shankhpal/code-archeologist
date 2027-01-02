package com.codearcheologist.service;

import com.codearcheologist.config.RestClientConfig;
import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.ingestion.ExtractedFile;
import com.codearcheologist.ingestion.ExtractionResult;
import com.codearcheologist.ingestion.ExtractionWarning;
import com.codearcheologist.ingestion.RepositoryFileFilter;
import com.codearcheologist.model.IngestionWarningCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class GitHubContentServiceTest {

    private static final String SAMPLE_SHA = "0123456789abcdef0123456789abcdef01234567";

    @TempDir
    Path tempDir;

    @Test
    void streamsZipToTempFileFiltersComputesMetadataAndDeletesTempFile() throws Exception {
        String mainJava = "package com.app;\n\npublic class Main {}\n";
        String appTest = "package com.app;\n\nclass AppTest {}\n";
        String oversized = "x".repeat(200);
        byte[] binaryJava = new byte[]{'p', 'a', 'c', 0, 'k'};

        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("repo-sha/README.md", "# Demo\nLine 2".getBytes(StandardCharsets.UTF_8));
        entries.put("repo-sha/src/main/java/com/app/Main.java", mainJava.getBytes(StandardCharsets.UTF_8));
        entries.put("repo-sha/src/test/java/com/app/AppTest.java", appTest.getBytes(StandardCharsets.UTF_8));
        entries.put("repo-sha/node_modules/pkg/index.js", "module.exports = {};".getBytes(StandardCharsets.UTF_8));
        entries.put("repo-sha/package-lock.json", "{}".getBytes(StandardCharsets.UTF_8));
        entries.put("repo-sha/dist/app.min.js", "var a=1;".getBytes(StandardCharsets.UTF_8));
        entries.put("repo-sha/dist/app.js.map", "{}".getBytes(StandardCharsets.UTF_8));
        entries.put("repo-sha/src/main/resources/empty.properties", "   \n\t ".getBytes(StandardCharsets.UTF_8));
        entries.put("repo-sha/assets/logo.png", new byte[]{(byte) 0x89, 'P', 'N', 'G'});
        entries.put("repo-sha/src/big.java", oversized.getBytes(StandardCharsets.UTF_8));
        entries.put("repo-sha/src/binary.java", binaryJava);

        byte[] zipBytes = buildZip(entries);

        RestClient.Builder builder = RestClient.builder();
        RestClientConfig.applyGitHubBearerHeader(builder, "ghp_demo_token");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RepositoryFileFilter filter = new RepositoryFileFilter(10, 128);
        GitHubContentService service = new GitHubContentService(builder, filter);

        server.expect(requestTo("https://codeload.github.com/Owner/Repo/zip/" + SAMPLE_SHA))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer ghp_demo_token"))
                .andRespond(withSuccess(zipBytes, MediaType.APPLICATION_OCTET_STREAM));

        ExtractionResult result = service.fetchAndExtract("Owner", "Repo", SAMPLE_SHA, tempDir);

        assertThat(result.truncated()).isFalse();
        assertThat(result.files())
                .extracting(ExtractedFile::path)
                .containsExactly(
                        "README.md",
                        "src/main/java/com/app/Main.java",
                        "src/test/java/com/app/AppTest.java"
                );

        ExtractedFile mainFile = result.files().get(1);
        assertThat(mainFile.content()).isEqualTo(mainJava);
        assertThat(mainFile.sizeBytes()).isEqualTo(mainJava.getBytes(StandardCharsets.UTF_8).length);
        assertThat(mainFile.lineCount()).isEqualTo(3);
        assertThat(mainFile.contentHash()).isEqualTo(sha256Hex(mainJava));
        assertThat(mainFile.isTest()).isFalse();

        ExtractedFile testFile = result.files().get(2);
        assertThat(testFile.isTest()).isTrue();

        assertThat(result.warnings())
                .extracting(ExtractionWarning::code, ExtractionWarning::filePath)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(IngestionWarningCode.FILE_TOO_LARGE, "src/big.java"),
                        org.assertj.core.groups.Tuple.tuple(IngestionWarningCode.BINARY_SKIPPED, "src/binary.java")
                );

        assertThat(result.filesSkipped()).isEqualTo(8);
        assertTempDirectoryIsEmpty(tempDir);
        server.verify();
    }

    @Test
    void enforcesMaxFilesCapDeterministicallyWithWarning() throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("repo-sha/README.md", "# Title".getBytes(StandardCharsets.UTF_8));
        entries.put("repo-sha/src/main/java/controller/AuthController.java", "class AuthController {}".getBytes(StandardCharsets.UTF_8));
        entries.put("repo-sha/src/main/java/service/AuthService.java", "class AuthService {}".getBytes(StandardCharsets.UTF_8));
        entries.put("repo-sha/src/test/java/AuthTest.java", "class AuthTest {}".getBytes(StandardCharsets.UTF_8));

        Path zipFile = tempDir.resolve("fixture.zip");
        Files.write(zipFile, buildZip(entries));

        GitHubContentService service = new GitHubContentService(
                RestClient.builder(),
                new RepositoryFileFilter(2, 10_000)
        );

        ExtractionResult result = service.extractFromZipFile(zipFile);

        assertThat(result.truncated()).isTrue();
        assertThat(result.files())
                .extracting(ExtractedFile::path)
                .containsExactly(
                        "README.md",
                        "src/main/java/controller/AuthController.java"
                );
        assertThat(result.filesSkipped()).isEqualTo(2);
        assertThat(result.warnings())
                .singleElement()
                .satisfies(warning -> {
                    assertThat(warning.code()).isEqualTo(IngestionWarningCode.FILE_CAP_REACHED);
                    assertThat(warning.filePath()).isNull();
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "../evil.java",
            "repo-sha/../../etc/passwd",
            "repo-sha/src/../../../escape.txt",
            "repo-sha\\..\\evil.java",
            "/etc/passwd",
            "C:/Windows/win.ini",
            "repo-sha/C:/Windows/evil.java",
            "repo-sha/./C:/Windows/evil.java",
            "repo-sha//etc/evil.java",
            "repo-sha/.//etc/evil.java"
    })
    void rejectsZipSlipEntriesAndDeletesTempFile(String maliciousEntry) throws Exception {
        byte[] zipBytes = buildZip(Map.of(
                maliciousEntry, "malicious".getBytes(StandardCharsets.UTF_8)
        ));

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubContentService service = new GitHubContentService(
                builder,
                new RepositoryFileFilter(100, 10_000)
        );

        server.expect(requestTo("https://codeload.github.com/Owner/Repo/zip/" + SAMPLE_SHA))
                .andRespond(withSuccess(zipBytes, MediaType.APPLICATION_OCTET_STREAM));

        assertThatThrownBy(() -> service.fetchAndExtract("Owner", "Repo", SAMPLE_SHA, tempDir))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getErrorCode()).isEqualTo(ErrorCode.GITHUB_REPO_UNAVAILABLE);
                    assertThat(apiEx.getMessage()).containsIgnoringCase("unsafe path");
                });

        assertTempDirectoryIsEmpty(tempDir);
        server.verify();
    }

    @Test
    void deletesTempFileOnCorruptZipAndOnEmptyArchive() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubContentService service = new GitHubContentService(
                builder,
                new RepositoryFileFilter(100, 10_000)
        );

        server.expect(requestTo("https://codeload.github.com/Owner/Repo/zip/" + SAMPLE_SHA))
                .andRespond(withSuccess("not-a-valid-zip".getBytes(StandardCharsets.UTF_8), MediaType.APPLICATION_OCTET_STREAM));

        assertThatThrownBy(() -> service.fetchAndExtract("Owner", "Repo", SAMPLE_SHA, tempDir))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.GITHUB_REPO_UNAVAILABLE);
        assertTempDirectoryIsEmpty(tempDir);
        server.verify();

        server.reset();
        server.expect(requestTo("https://codeload.github.com/Owner/Repo/zip/" + SAMPLE_SHA))
                .andRespond(withSuccess(new byte[0], MediaType.APPLICATION_OCTET_STREAM));

        assertThatThrownBy(() -> service.fetchAndExtract("Owner", "Repo", SAMPLE_SHA, tempDir))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.GITHUB_REPO_UNAVAILABLE);
        assertTempDirectoryIsEmpty(tempDir);
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 429})
    void translatesRateLimitErrorsAndDeletesTempFile(int statusCode) {
        RestClient.Builder builder = RestClient.builder();
        RestClientConfig.applyGitHubBearerHeader(builder, "ghp_hidden");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubContentService service = new GitHubContentService(
                builder,
                new RepositoryFileFilter(100, 10_000)
        );

        server.expect(requestTo("https://codeload.github.com/Owner/Repo/zip/" + SAMPLE_SHA))
                .andRespond(withStatus(HttpStatus.valueOf(statusCode)).body("rate limit secret ghp_hidden"));

        assertThatThrownBy(() -> service.fetchAndExtract("Owner", "Repo", SAMPLE_SHA, tempDir))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getErrorCode()).isEqualTo(ErrorCode.GITHUB_RATE_LIMITED);
                    assertThat(apiEx.getMessage()).doesNotContain("ghp_hidden");
                });

        assertTempDirectoryIsEmpty(tempDir);
        server.verify();
    }

    @Test
    void translates404AndDeletesTempFile() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubContentService service = new GitHubContentService(
                builder,
                new RepositoryFileFilter(100, 10_000)
        );

        server.expect(requestTo("https://codeload.github.com/Owner/Repo/zip/" + SAMPLE_SHA))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> service.fetchAndExtract("Owner", "Repo", SAMPLE_SHA, tempDir))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.GITHUB_REPO_UNAVAILABLE);

        assertTempDirectoryIsEmpty(tempDir);
        server.verify();
    }

    @Test
    void preservesBackwardCompatibleGetRepositoryContentsByBranch() throws Exception {
        byte[] zipBytes = buildZip(Map.of(
                "Repo-main/src/App.java", "public class App {}".getBytes(StandardCharsets.UTF_8)
        ));

        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubContentService service = new GitHubContentService(
                builder,
                new RepositoryFileFilter(100, 10_000)
        );

        server.expect(requestTo("https://codeload.github.com/Owner/Repo/zip/refs/heads/main"))
                .andRespond(withSuccess(zipBytes, MediaType.APPLICATION_OCTET_STREAM));

        List<GitHubContentService.RepositoryFile> files =
                service.getRepositoryContents("Owner", "Repo", "main");

        assertThat(files).containsExactly(
                new GitHubContentService.RepositoryFile("src/App.java", "public class App {}")
        );
        server.verify();
    }

    @Test
    void handlesEmptyTreeAndLineCounts() throws Exception {
        byte[] zipBytes = buildZip(Map.of(
                "repo-sha/node_modules/a/index.js", "module.exports = 1;".getBytes(StandardCharsets.UTF_8)
        ));

        Path zipFile = tempDir.resolve("empty-eligible.zip");
        Files.write(zipFile, zipBytes);

        GitHubContentService service = new GitHubContentService(
                RestClient.builder(),
                new RepositoryFileFilter(100, 10_000)
        );

        ExtractionResult result = service.extractFromZipFile(zipFile);

        assertThat(result.files()).isEmpty();
        assertThat(result.warnings()).isEmpty();
        assertThat(result.filesSkipped()).isEqualTo(1);
        assertThat(result.truncated()).isFalse();

        assertThat(GitHubContentService.countLines("")).isZero();
        assertThat(GitHubContentService.countLines("single")).isEqualTo(1);
        assertThat(GitHubContentService.countLines("a\nb")).isEqualTo(2);
        assertThat(GitHubContentService.countLines("a\nb\n")).isEqualTo(2);
        assertThat(GitHubContentService.countLines("a\r\nb\r\nc")).isEqualTo(3);
    }

    @Test
    void boundsSpoofedEntryReadsDownloadSizeEntryCountAndTotalExtractedBytes() throws Exception {
        // 1. Bounded InputStream read rejects oversized stream regardless of declared ZipEntry size (-1 / spoofed).
        byte[] payload = "x".repeat(250).getBytes(StandardCharsets.UTF_8);
        GitHubContentService.EntryReadResult entryResult =
                GitHubContentService.readEntryBounded(new java.io.ByteArrayInputStream(payload), 128, 10_000);
        assertThat(entryResult.tooLarge()).isTrue();
        assertThat(entryResult.archiveBudgetExceeded()).isFalse();

        // 2. Remaining archive budget rejects entry even when within per-entry cap.
        GitHubContentService.EntryReadResult budgetResult =
                GitHubContentService.readEntryBounded(new java.io.ByteArrayInputStream(payload), 500, 100);
        assertThat(budgetResult.archiveBudgetExceeded()).isTrue();

        // 3. Download size cap aborts streaming and deletes partial temp file.
        byte[] zipBytes = buildZip(Map.of(
                "repo-sha/src/App.java", "public class App {}".repeat(20).getBytes(StandardCharsets.UTF_8)
        ));
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubContentService tinyDownloadService = new GitHubContentService(
                builder,
                new RepositoryFileFilter(100, 10_000),
                64L,
                100,
                10_000L
        );
        server.expect(requestTo("https://codeload.github.com/Owner/Repo/zip/" + SAMPLE_SHA))
                .andRespond(withSuccess(zipBytes, MediaType.APPLICATION_OCTET_STREAM));
        assertThatThrownBy(() -> tinyDownloadService.fetchAndExtract("Owner", "Repo", SAMPLE_SHA, tempDir))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getErrorCode()).isEqualTo(ErrorCode.GITHUB_REPO_UNAVAILABLE);
                    assertThat(apiEx.getMessage()).containsIgnoringCase("download size");
                });
        assertTempDirectoryIsEmpty(tempDir);
        server.verify();

        // 4. Entry count cap rejects oversized archive.
        Path manyEntriesZip = tempDir.resolve("many.zip");
        Files.write(manyEntriesZip, buildZip(Map.of(
                "repo-sha/a.java", "class A {}".getBytes(StandardCharsets.UTF_8),
                "repo-sha/b.java", "class B {}".getBytes(StandardCharsets.UTF_8),
                "repo-sha/c.java", "class C {}".getBytes(StandardCharsets.UTF_8)
        )));
        GitHubContentService tinyEntriesService = new GitHubContentService(
                RestClient.builder(),
                new RepositoryFileFilter(100, 10_000),
                10_000L,
                2,
                10_000L
        );
        assertThatThrownBy(() -> tinyEntriesService.extractFromZipFile(manyEntriesZip))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getErrorCode()).isEqualTo(ErrorCode.GITHUB_REPO_UNAVAILABLE);
                    assertThat(apiEx.getMessage()).containsIgnoringCase("entry count");
                });

        // 5. Total extracted bytes cap rejects archive even when each entry fits max-file-bytes.
        GitHubContentService tinyExtractedService = new GitHubContentService(
                RestClient.builder(),
                new RepositoryFileFilter(100, 10_000),
                10_000L,
                100,
                20L
        );
        assertThatThrownBy(() -> tinyExtractedService.extractFromZipFile(manyEntriesZip))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getErrorCode()).isEqualTo(ErrorCode.GITHUB_REPO_UNAVAILABLE);
                    assertThat(apiEx.getMessage()).containsIgnoringCase("extracted size");
                });
    }

    @Test
    void rejectsInvalidCommitShaBeforeMakingHttpRequest() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubContentService service = new GitHubContentService(
                builder,
                new RepositoryFileFilter(100, 10_000)
        );

        assertThatThrownBy(() -> service.fetchAndExtract("Owner", "Repo", "../not-a-sha", tempDir))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_ERROR);

        server.verify();
    }

    private static byte[] buildZip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                ZipEntry zipEntry = new ZipEntry(entry.getKey());
                zos.putNextEntry(zipEntry);
                zos.write(entry.getValue());
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static String sha256Hex(String content) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    private static void assertTempDirectoryIsEmpty(Path dir) {
        try (Stream<Path> files = Files.list(dir)) {
            assertThat(files.toList()).isEmpty();
        } catch (IOException ex) {
            throw new AssertionError("Failed to inspect temp directory", ex);
        }
    }
}
