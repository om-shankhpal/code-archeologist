package com.codearcheologist.service;

import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.ingestion.ExtractedFile;
import com.codearcheologist.ingestion.ExtractionResult;
import com.codearcheologist.ingestion.ExtractionWarning;
import com.codearcheologist.ingestion.RepositoryFileFilter;
import com.codearcheologist.model.IngestionWarningCode;
import com.codearcheologist.support.RepositoryUrlNormalizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Streams GitHub repository ZIP archives to a temporary file on disk (avoiding whole-archive
 * in-memory buffering), validates entries against zip-slip traversal, applies {@link RepositoryFileFilter}
 * rules, and always deletes temporary files in {@code finally}.
 */
@Service
public class GitHubContentService {

    private static final Logger log = LoggerFactory.getLogger(GitHubContentService.class);
    private static final int STREAM_BUFFER_BYTES = 8192;
    private static final long MAX_ARCHIVE_BYTES = 200L * 1024 * 1024;
    private static final int MAX_ZIP_ENTRIES = 50_000;
    private static final long MAX_TOTAL_EXTRACTED_BYTES = 256L * 1024 * 1024;
    private static final Pattern COMMIT_SHA_PATTERN = Pattern.compile("^[0-9a-fA-F]{7,64}$");
    private static final Pattern WINDOWS_DRIVE_PATTERN = Pattern.compile("^[A-Za-z]:.*");
    private static final Path VIRTUAL_ROOT = Path.of("repo-root").toAbsolutePath().normalize();

    private final RestClient restClient;
    private final RepositoryFileFilter fileFilter;
    private final long maxArchiveBytes;
    private final int maxZipEntries;
    private final long maxTotalExtractedBytes;

    @org.springframework.beans.factory.annotation.Autowired
    public GitHubContentService(
            @Qualifier("githubRestClientBuilder") RestClient.Builder builder,
            RepositoryFileFilter fileFilter
    ) {
        this(builder, fileFilter, MAX_ARCHIVE_BYTES, MAX_ZIP_ENTRIES, MAX_TOTAL_EXTRACTED_BYTES);
    }

    GitHubContentService(
            RestClient.Builder builder,
            RepositoryFileFilter fileFilter,
            long maxArchiveBytes,
            int maxZipEntries,
            long maxTotalExtractedBytes
    ) {
        this.restClient = builder
                .baseUrl("https://codeload.github.com")
                .defaultHeader(HttpHeaders.USER_AGENT, "Code-Archeologist")
                .build();
        this.fileFilter = fileFilter;
        this.maxArchiveBytes = maxArchiveBytes;
        this.maxZipEntries = maxZipEntries;
        this.maxTotalExtractedBytes = maxTotalExtractedBytes;
    }

    /**
     * Downloads the repository archive for the given commit SHA to a temporary file, extracts
     * eligible source files with SHA-256 content hashes and {@code isTest} tags, and applies
     * deterministic {@code max-files} truncation.
     *
     * @param owner      repository owner segment
     * @param repository repository name segment
     * @param commitSha  target commit SHA (7–64 hex characters)
     * @return extracted files, warnings, skipped count (including cap-dropped files), and truncation flag
     */
    public ExtractionResult fetchAndExtract(String owner, String repository, String commitSha) {
        return fetchAndExtract(owner, repository, commitSha, null);
    }

    ExtractionResult fetchAndExtract(
            String owner,
            String repository,
            String commitSha,
            Path tempDirectory
    ) {
        validateOwnerAndRepo(owner, repository);
        validateCommitSha(commitSha);

        return downloadAndExtract(
                "/{owner}/{repository}/zip/{commitSha}",
                owner,
                repository,
                commitSha,
                tempDirectory
        );
    }

    /**
     * Downloads and extracts repository files for a branch ref.
     * Retained for backward compatibility with v1 callers ({@link RepositoryIngestionService}).
     */
    public List<RepositoryFile> getRepositoryContents(
            String owner,
            String repository,
            String branch
    ) {
        validateOwnerAndRepo(owner, repository);
        validateBranchRef(branch);

        ExtractionResult result = downloadAndExtract(
                "/{owner}/{repository}/zip/refs/heads/{branch}",
                owner,
                repository,
                branch,
                null
        );

        return result.files().stream()
                .map(file -> new RepositoryFile(file.path(), file.content()))
                .toList();
    }

    /**
     * Extracts and filters eligible files from a local ZIP archive on disk.
     *
     * <p>Uses a two-pass scan over the archive: Pass 1 validates every entry path (both before
     * and after stripping GitHub's top-level folder prefix), enforces the max-entry bound, and
     * filters ineligible / declared-oversized entries; Pass 2 decompresses candidates in
     * deterministic priority order only up to {@code max-files}, bounding both per-entry and
     * total extracted bytes at the {@link InputStream} level.</p>
     */
    ExtractionResult extractFromZipFile(Path zipPath) {
        List<CandidateEntry> candidates = new ArrayList<>();
        List<ExtractionWarning> warnings = new ArrayList<>();
        int filesSkipped = 0;

        try (ZipFile zipFile = new ZipFile(zipPath.toFile(), StandardCharsets.UTF_8)) {
            int entryCount = 0;
            Enumeration<? extends ZipEntry> entries = zipFile.entries();
            while (entries.hasMoreElements()) {
                entryCount++;
                if (entryCount > maxZipEntries) {
                    throw new ApiException(
                            ErrorCode.GITHUB_REPO_UNAVAILABLE,
                            "Repository archive exceeds the maximum allowed entry count."
                    );
                }

                ZipEntry entry = entries.nextElement();
                String entryName = entry.getName();

                // Always validate every entry name against zip-slip before skipping anything.
                validateZipEntryPath(entryName);

                if (entry.isDirectory()) {
                    continue;
                }

                String relativePath = stripArchiveRootDirectory(entryName);
                if (relativePath == null || relativePath.isBlank() || relativePath.endsWith("/")) {
                    filesSkipped++;
                    continue;
                }

                // Re-validate after stripping GitHub's top-level archive folder prefix to block
                // entries such as "repo-sha/C:/evil.java" or "repo-sha//etc/evil.java".
                validateZipEntryPath(relativePath);

                if (!fileFilter.isPathEligible(relativePath)) {
                    filesSkipped++;
                    continue;
                }

                long declaredSize = entry.getSize();
                if (declaredSize > fileFilter.getMaxFileBytes()) {
                    filesSkipped++;
                    warnings.add(new ExtractionWarning(
                            relativePath,
                            IngestionWarningCode.FILE_TOO_LARGE,
                            "Skipped file exceeding max size of " + fileFilter.getMaxFileBytes()
                                    + " bytes (" + declaredSize + " bytes)."
                    ));
                    continue;
                }

                candidates.add(new CandidateEntry(
                        entry,
                        relativePath,
                        fileFilter.isTestFile(relativePath)
                ));
            }

            candidates.sort((a, b) -> fileFilter.comparePriority(
                    a.relativePath(), a.isTest(), b.relativePath(), b.isTest()
            ));

            List<ExtractedFile> retained = new ArrayList<>();
            long totalExtractedBytes = 0L;
            boolean truncated = false;
            int droppedCount = 0;

            for (int i = 0; i < candidates.size(); i++) {
                if (retained.size() >= fileFilter.getMaxFiles()) {
                    truncated = true;
                    droppedCount = candidates.size() - i;
                    break;
                }

                CandidateEntry candidate = candidates.get(i);
                long remainingBudget = maxTotalExtractedBytes - totalExtractedBytes;
                EntryReadResult readResult;
                try (InputStream entryStream = zipFile.getInputStream(candidate.entry())) {
                    readResult = readEntryBounded(
                            entryStream,
                            fileFilter.getMaxFileBytes(),
                            remainingBudget
                    );
                }

                if (readResult.archiveBudgetExceeded()) {
                    throw new ApiException(
                            ErrorCode.GITHUB_REPO_UNAVAILABLE,
                            "Repository archive exceeds the maximum allowed extracted size."
                    );
                }

                if (readResult.tooLarge()) {
                    filesSkipped++;
                    warnings.add(new ExtractionWarning(
                            candidate.relativePath(),
                            IngestionWarningCode.FILE_TOO_LARGE,
                            "Skipped file exceeding max size of " + fileFilter.getMaxFileBytes() + " bytes."
                    ));
                    continue;
                }

                byte[] rawBytes = readResult.bytes();
                totalExtractedBytes += rawBytes.length;

                if (fileFilter.isBinary(rawBytes, rawBytes.length)) {
                    filesSkipped++;
                    warnings.add(new ExtractionWarning(
                            candidate.relativePath(),
                            IngestionWarningCode.BINARY_SKIPPED,
                            "Skipped binary file detected via null byte in first 8 KB."
                    ));
                    continue;
                }

                String content = new String(rawBytes, StandardCharsets.UTF_8);
                if (content.isBlank()) {
                    filesSkipped++;
                    continue;
                }

                String contentHash = sha256Hex(content.getBytes(StandardCharsets.UTF_8));
                int lineCount = countLines(content);

                retained.add(new ExtractedFile(
                        candidate.relativePath(),
                        content,
                        rawBytes.length,
                        lineCount,
                        contentHash,
                        candidate.isTest()
                ));
            }

            if (truncated) {
                filesSkipped += droppedCount;
                warnings.add(new ExtractionWarning(
                        null,
                        IngestionWarningCode.FILE_CAP_REACHED,
                        "Repository exceeded the max file cap (" + fileFilter.getMaxFiles() + "); retained "
                                + retained.size() + " of " + (retained.size() + droppedCount) + " eligible files."
                ));
            }

            return new ExtractionResult(retained, warnings, filesSkipped, truncated);
        } catch (ApiException ex) {
            throw ex;
        } catch (IOException ex) {
            log.warn("Failed to extract repository ZIP archive ({})", ex.getClass().getSimpleName());
            throw new ApiException(
                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                    "Could not extract repository archive."
            );
        }
    }

    private ExtractionResult downloadAndExtract(
            String uriTemplate,
            String owner,
            String repository,
            String ref,
            Path tempDirectory
    ) {
        Path tempZip = createTempArchive(tempDirectory);
        try {
            downloadArchiveToFile(uriTemplate, owner, repository, ref, tempZip);
            return extractFromZipFile(tempZip);
        } finally {
            deleteTempFileQuietly(tempZip);
        }
    }

    private Path createTempArchive(Path tempDirectory) {
        try {
            return tempDirectory != null
                    ? Files.createTempFile(tempDirectory, "code-archeologist-repo-", ".zip")
                    : Files.createTempFile("code-archeologist-repo-", ".zip");
        } catch (IOException ex) {
            log.warn("Failed to create temporary archive file ({})", ex.getClass().getSimpleName());
            throw new ApiException(
                    ErrorCode.INTERNAL_ERROR,
                    "Unable to prepare temporary storage for repository archive."
            );
        }
    }

    private void downloadArchiveToFile(
            String uriTemplate,
            String owner,
            String repository,
            String ref,
            Path destination
    ) {
        try {
            restClient.get()
                    .uri(uriTemplate, owner, repository, ref)
                    .exchange((request, response) -> {
                        HttpStatusCode status = response.getStatusCode();
                        if (status.isError()) {
                            throw GitHubRepositoryService.translateHttpError(status);
                        }

                        long bytesCopied;
                        try (InputStream body = response.getBody()) {
                            if (body == null) {
                                throw new ApiException(
                                        ErrorCode.GITHUB_REPO_UNAVAILABLE,
                                        "GitHub returned an empty repository archive."
                                );
                            }
                            bytesCopied = copyStreamBounded(body, destination, maxArchiveBytes);
                        }

                        if (bytesCopied == 0L) {
                            throw new ApiException(
                                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                                    "GitHub returned an empty repository archive."
                            );
                        }
                        return null;
                    });
        } catch (ApiException ex) {
            throw ex;
        } catch (RestClientResponseException ex) {
            throw GitHubRepositoryService.translateHttpError(ex.getStatusCode());
        } catch (ResourceAccessException ex) {
            log.warn("Unable to reach GitHub archive endpoint ({})", ex.getClass().getSimpleName());
            throw new ApiException(
                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                    "Unable to download repository archive from GitHub right now."
            );
        } catch (RestClientException ex) {
            log.warn("GitHub archive download failed ({})", ex.getClass().getSimpleName());
            throw new ApiException(
                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                    "Could not download repository archive from GitHub."
            );
        }
    }

    private static void deleteTempFileQuietly(Path tempZip) {
        if (tempZip == null) {
            return;
        }
        try {
            Files.deleteIfExists(tempZip);
        } catch (IOException ex) {
            log.warn("Failed to delete temporary repository archive ({})", ex.getClass().getSimpleName());
        }
    }

    private static void validateOwnerAndRepo(String owner, String repository) {
        if (owner == null || repository == null) {
            throw new ApiException(
                    ErrorCode.INVALID_REPOSITORY_URL,
                    "Only valid public GitHub repository URLs (github.com/owner/repo) are supported.",
                    Map.of("repositoryUrl", "owner and repository are required")
            );
        }
        RepositoryUrlNormalizer.validateSlug(owner + "/" + repository);
    }

    private static void validateCommitSha(String commitSha) {
        if (commitSha == null || !COMMIT_SHA_PATTERN.matcher(commitSha).matches()) {
            throw new ApiException(
                    ErrorCode.VALIDATION_ERROR,
                    "Commit SHA must be a valid 7 to 64 character hexadecimal string.",
                    Map.of("commitSha", "must match ^[0-9a-fA-F]{7,64}$")
            );
        }
    }

    private static void validateBranchRef(String branch) {
        if (branch == null || branch.isBlank()) {
            throw new ApiException(
                    ErrorCode.VALIDATION_ERROR,
                    "Branch name is required.",
                    Map.of("branch", "is required")
            );
        }
        if (branch.indexOf('\\') >= 0
                || branch.indexOf('?') >= 0
                || branch.indexOf('#') >= 0
                || branch.indexOf('\0') >= 0
                || branch.contains("..")
                || containsControlChar(branch)) {
            throw new ApiException(
                    ErrorCode.VALIDATION_ERROR,
                    "Branch name contains invalid characters.",
                    Map.of("branch", "contains invalid characters")
            );
        }
    }

    private static boolean containsControlChar(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch < 0x20 || ch == 0x7F || Character.isISOControl(ch)) {
                return true;
            }
        }
        return false;
    }

    private static void validateZipEntryPath(String entryName) {
        if (entryName == null || entryName.isBlank()) {
            throw unsafeZipEntry();
        }
        if (entryName.indexOf('\0') >= 0
                || entryName.indexOf('\\') >= 0
                || entryName.startsWith("/")
                || WINDOWS_DRIVE_PATTERN.matcher(entryName).matches()) {
            throw unsafeZipEntry();
        }

        String[] segments = entryName.split("/", -1);
        for (String segment : segments) {
            if ("..".equals(segment)) {
                throw unsafeZipEntry();
            }
        }

        Path resolved;
        try {
            resolved = VIRTUAL_ROOT.resolve(entryName).normalize();
        } catch (InvalidPathException ex) {
            throw unsafeZipEntry();
        }
        if (!resolved.startsWith(VIRTUAL_ROOT)) {
            throw unsafeZipEntry();
        }
    }

    private static ApiException unsafeZipEntry() {
        return new ApiException(
                ErrorCode.GITHUB_REPO_UNAVAILABLE,
                "Repository archive contains an unsafe path."
        );
    }

    private static String stripArchiveRootDirectory(String entryName) {
        int firstSlash = entryName.indexOf('/');
        if (firstSlash < 0 || firstSlash + 1 >= entryName.length()) {
            return null;
        }
        String relative = entryName.substring(firstSlash + 1);
        while (relative.startsWith("./")) {
            relative = relative.substring(2);
        }
        return relative;
    }

    private static long copyStreamBounded(InputStream input, Path destination, long maxBytes)
            throws IOException {
        byte[] buffer = new byte[STREAM_BUFFER_BYTES];
        long total = 0L;
        int read;
        try (OutputStream out = Files.newOutputStream(destination)) {
            while ((read = input.read(buffer)) != -1) {
                if (read > maxBytes - total) {
                    throw new ApiException(
                            ErrorCode.GITHUB_REPO_UNAVAILABLE,
                            "Repository archive exceeds the maximum allowed download size."
                    );
                }
                out.write(buffer, 0, read);
                total += read;
            }
        }
        return total;
    }

    static EntryReadResult readEntryBounded(InputStream input, int maxEntryBytes, long maxRemainingArchiveBytes)
            throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.min(maxEntryBytes, STREAM_BUFFER_BYTES));
        byte[] buffer = new byte[STREAM_BUFFER_BYTES];
        int totalRead = 0;
        int bytesRead;

        while ((bytesRead = input.read(buffer)) != -1) {
            if (bytesRead > maxEntryBytes - totalRead) {
                return EntryReadResult.oversized();
            }
            if (bytesRead > maxRemainingArchiveBytes - totalRead) {
                return EntryReadResult.budgetExceeded();
            }
            output.write(buffer, 0, bytesRead);
            totalRead += bytesRead;
        }

        return EntryReadResult.ok(output.toByteArray());
    }

    static int countLines(String content) {
        if (content == null || content.isEmpty()) {
            return 0;
        }
        int lines = 1;
        int len = content.length();
        for (int i = 0; i < len; i++) {
            char ch = content.charAt(i);
            if (ch == '\r') {
                if (i + 1 < len && content.charAt(i + 1) == '\n') {
                    i++;
                }
                if (i + 1 < len) {
                    lines++;
                }
            } else if (ch == '\n' && i + 1 < len) {
                lines++;
            }
        }
        return lines;
    }

    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable.", ex);
        }
    }

    private record CandidateEntry(ZipEntry entry, String relativePath, boolean isTest) {
    }

    record EntryReadResult(byte[] bytes, boolean tooLarge, boolean archiveBudgetExceeded) {
        private static EntryReadResult ok(byte[] bytes) {
            return new EntryReadResult(bytes, false, false);
        }

        private static EntryReadResult oversized() {
            return new EntryReadResult(new byte[0], true, false);
        }

        private static EntryReadResult budgetExceeded() {
            return new EntryReadResult(new byte[0], false, true);
        }
    }

    public record RepositoryFile(String path, String content) {
    }
}
