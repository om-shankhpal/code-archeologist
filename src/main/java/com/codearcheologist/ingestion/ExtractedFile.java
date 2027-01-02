package com.codearcheologist.ingestion;

/**
 * A single eligible source file extracted from a repository archive.
 *
 * @param path        normalized repo-relative POSIX path
 * @param content     UTF-8 decoded file contents
 * @param sizeBytes   original byte size of the file entry in the archive
 * @param lineCount   line count (0 for empty, trailing newline does not add an extra line)
 * @param contentHash lowercase 64-character SHA-256 hex digest of UTF-8 content
 * @param isTest      whether the file matches test directory or naming conventions
 */
public record ExtractedFile(
        String path,
        String content,
        int sizeBytes,
        int lineCount,
        String contentHash,
        boolean isTest
) {
}
