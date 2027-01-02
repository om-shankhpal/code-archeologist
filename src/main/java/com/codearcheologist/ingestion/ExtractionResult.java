package com.codearcheologist.ingestion;

import java.util.List;

/**
 * Result of streaming, filtering, and capping files from a GitHub repository archive.
 *
 * @param files        retained eligible files in deterministic priority order
 * @param warnings     warnings collected during extraction (e.g., {@code FILE_TOO_LARGE}, {@code BINARY_SKIPPED}, {@code FILE_CAP_REACHED})
 * @param filesSkipped number of archive file entries excluded or skipped before retention
 * @param truncated    {@code true} when eligible files exceeded the configured {@code max-files} cap
 */
public record ExtractionResult(
        List<ExtractedFile> files,
        List<ExtractionWarning> warnings,
        int filesSkipped,
        boolean truncated
) {
    public ExtractionResult {
        files = List.copyOf(files);
        warnings = List.copyOf(warnings);
    }
}
