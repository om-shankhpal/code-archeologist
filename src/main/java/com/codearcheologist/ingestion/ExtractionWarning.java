package com.codearcheologist.ingestion;

import com.codearcheologist.model.IngestionWarningCode;

/**
 * Warning recorded during repository archive extraction or filtering.
 *
 * @param filePath repo-relative POSIX path, or {@code null} for job-level warnings such as file-cap truncation
 * @param code     canonical warning code
 * @param message  human-readable explanation safe to return via APIs
 */
public record ExtractionWarning(
        String filePath,
        IngestionWarningCode code,
        String message
) {
}
