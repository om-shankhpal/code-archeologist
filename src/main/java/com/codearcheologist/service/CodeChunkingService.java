package com.codearcheologist.service;

import com.codearcheologist.ingestion.ExtractedFile;
import com.codearcheologist.model.SymbolKind;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Splits repository source files into line-aware code chunks carrying accurate 1-based
 * line bounds, language tags, SHA-256 content hashes, and unique revision-scoped vector IDs.
 *
 * <p>M2-03 upgrades chunking to symbol-aware parsing behind the {@code LanguageParser} SPI
 * and replaces this service.</p>
 */
@Service
public class CodeChunkingService {

    static final int DEFAULT_CHUNK_SIZE_CHARS = 1200;
    static final int DEFAULT_OVERLAP_CHARS = 200;

    private final int maxChunkChars;
    private final int overlapChars;

    public CodeChunkingService() {
        this(DEFAULT_CHUNK_SIZE_CHARS, DEFAULT_OVERLAP_CHARS);
    }

    public CodeChunkingService(int maxChunkChars, int overlapChars) {
        if (maxChunkChars <= 0) {
            throw new IllegalArgumentException("maxChunkChars must be > 0.");
        }
        if (overlapChars < 0 || overlapChars >= maxChunkChars) {
            throw new IllegalArgumentException("overlapChars must be in [0, maxChunkChars).");
        }
        this.maxChunkChars = maxChunkChars;
        this.overlapChars = overlapChars;
    }

    /**
     * Produces line-aware chunks for an extracted file. Every chunk satisfies
     * {@code 1 <= startLine <= endLine <= file.lineCount()} and never splits a line mid-way.
     *
     * <p>Each chunk receives a fresh revision-scoped {@code vectorId} derived from
     * {@code repositorySlug}, {@code jobId}, file path, and {@code chunkIndex}, ensuring
     * stale-vector deletions after re-indexing never collide with newly upserted vectors.</p>
     */
    public List<CodeChunkDatum> chunkFile(
            ExtractedFile file,
            String repositorySlug,
            UUID jobId,
            String language
    ) {
        if (file == null || file.content() == null || file.content().isBlank()) {
            return List.of();
        }
        String resolvedLanguage = (language == null || language.isBlank())
                ? detectLanguage(file.path())
                : language;

        List<String> lines = splitLines(file.content());
        if (lines.isEmpty()) {
            return List.of();
        }

        List<CodeChunkDatum> chunks = new ArrayList<>();
        int totalLines = lines.size();
        int startIdx = 0;
        int chunkIndex = 0;

        while (startIdx < totalLines) {
            int endIdx = startIdx;
            int charCount = 0;

            while (endIdx < totalLines) {
                int lineLen = lines.get(endIdx).length() + (endIdx > startIdx ? 1 : 0);
                if (endIdx > startIdx && charCount + lineLen > maxChunkChars) {
                    break;
                }
                charCount += lineLen;
                endIdx++;
            }

            // Prefer breaking on a blank line in the second half of the window (when not at EOF).
            if (endIdx < totalLines && endIdx - startIdx > 2) {
                int preferredBreak = findBlankLineBreak(lines, startIdx, endIdx);
                if (preferredBreak > startIdx) {
                    endIdx = preferredBreak;
                }
            }

            String chunkContent = joinLines(lines, startIdx, endIdx);
            if (!chunkContent.isBlank()) {
                int startLine = startIdx + 1;
                int endLine = endIdx;
                String contentHash = sha256Hex(chunkContent.getBytes(StandardCharsets.UTF_8));
                int tokenEstimate = estimateTokens(chunkContent);
                String vectorId = buildVectorId(repositorySlug, jobId, file.path(), chunkIndex);

                chunks.add(new CodeChunkDatum(
                        vectorId,
                        chunkIndex,
                        null,
                        SymbolKind.BLOCK,
                        resolvedLanguage,
                        startLine,
                        endLine,
                        contentHash,
                        file.isTest(),
                        tokenEstimate,
                        chunkContent
                ));
                chunkIndex++;
            }

            if (endIdx >= totalLines) {
                break;
            }

            int nextStart = computeOverlapStart(lines, startIdx, endIdx);
            startIdx = Math.max(startIdx + 1, nextStart);
        }

        return chunks;
    }

    /**
     * Resolves a concise normalized language name from a repo-relative file path.
     */
    public static String detectLanguage(String path) {
        if (path == null || path.isBlank()) {
            return "text";
        }
        String normalized = path.replace('\\', '/');
        int lastSlash = normalized.lastIndexOf('/');
        String fileName = (lastSlash >= 0 ? normalized.substring(lastSlash + 1) : normalized)
                .toLowerCase(Locale.ROOT);

        if ("dockerfile".equals(fileName)) {
            return "dockerfile";
        }
        if ("go.mod".equals(fileName)) {
            return "go";
        }
        if ("requirements.txt".equals(fileName)) {
            return "text";
        }

        int dotIndex = fileName.lastIndexOf('.');
        if (dotIndex < 0) {
            return "text";
        }

        return switch (fileName.substring(dotIndex)) {
            case ".java" -> "java";
            case ".ts", ".tsx" -> "typescript";
            case ".js", ".jsx", ".mjs", ".cjs" -> "javascript";
            case ".py" -> "python";
            case ".go" -> "go";
            case ".sql" -> "sql";
            case ".md" -> "markdown";
            case ".yml", ".yaml" -> "yaml";
            case ".json" -> "json";
            case ".xml" -> "xml";
            case ".html" -> "html";
            case ".css" -> "css";
            case ".properties" -> "properties";
            case ".toml" -> "toml";
            case ".gradle", ".kts" -> "gradle";
            case ".sh" -> "shell";
            default -> "text";
        };
    }

    /**
     * Legacy v1 chunking method retained temporarily until M2-03 removes this service.
     *
     * @deprecated Use {@link #chunkFile(ExtractedFile, String, UUID, String)} instead.
     */
    @Deprecated
    public List<Document> chunkFiles(
            List<RepositoryIngestionService.RepositoryFile> files,
            String repositoryUrl
    ) {
        List<Document> documents = new ArrayList<>();

        for (RepositoryIngestionService.RepositoryFile file : files) {
            String content = file.content();
            if (content == null || content.isBlank()) {
                continue;
            }

            int start = 0;
            int chunkIndex = 0;

            while (start < content.length()) {
                int end = Math.min(start + maxChunkChars, content.length());

                if (end < content.length()) {
                    int newline = content.lastIndexOf('\n', end);
                    if (newline > start + maxChunkChars / 2) {
                        end = newline + 1;
                    }
                }

                String chunk = content.substring(start, end).trim();
                if (!chunk.isBlank()) {
                    String uniqueKey = repositoryUrl + ":" + file.path() + ":" + chunkIndex;
                    String id = UUID.nameUUIDFromBytes(
                            uniqueKey.getBytes(StandardCharsets.UTF_8)
                    ).toString();

                    Map<String, Object> metadata = new HashMap<>();
                    metadata.put("filePath", file.path());
                    metadata.put("chunkIndex", chunkIndex);
                    metadata.put("repositoryUrl", repositoryUrl);

                    documents.add(new Document(id, chunk, metadata));
                    chunkIndex++;
                }

                if (end >= content.length()) {
                    break;
                }

                start = end - overlapChars;
            }
        }

        return documents;
    }

    private int findBlankLineBreak(List<String> lines, int startIdx, int endIdx) {
        int midpoint = startIdx + (endIdx - startIdx) / 2;
        for (int i = endIdx - 1; i >= midpoint; i--) {
            if (lines.get(i).isBlank()) {
                return i;
            }
        }
        return -1;
    }

    private int computeOverlapStart(List<String> lines, int startIdx, int endIdx) {
        if (overlapChars <= 0) {
            return endIdx;
        }
        int accumulated = 0;
        int overlapStart = endIdx;
        for (int i = endIdx - 1; i > startIdx; i--) {
            int lineLen = lines.get(i).length() + 1;
            if (accumulated + lineLen > overlapChars) {
                break;
            }
            accumulated += lineLen;
            overlapStart = i;
            if (accumulated >= overlapChars) {
                break;
            }
        }
        return overlapStart;
    }

    static List<String> splitLines(String content) {
        if (content == null || content.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        int start = 0;
        int len = content.length();
        for (int i = 0; i < len; i++) {
            char ch = content.charAt(i);
            if (ch == '\r') {
                lines.add(content.substring(start, i));
                if (i + 1 < len && content.charAt(i + 1) == '\n') {
                    i++;
                }
                start = i + 1;
            } else if (ch == '\n') {
                lines.add(content.substring(start, i));
                start = i + 1;
            }
        }
        if (start < len) {
            lines.add(content.substring(start, len));
        }
        return lines;
    }

    private static String joinLines(List<String> lines, int startIdx, int endIdx) {
        StringBuilder sb = new StringBuilder();
        for (int i = startIdx; i < endIdx; i++) {
            if (i > startIdx) {
                sb.append('\n');
            }
            sb.append(lines.get(i));
        }
        return sb.toString();
    }

    static int estimateTokens(String content) {
        if (content == null || content.isEmpty()) {
            return 0;
        }
        return Math.max(1, (content.length() + 3) / 4);
    }

    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable.", ex);
        }
    }

    static String buildVectorId(String repositorySlug, UUID jobId, String filePath, int chunkIndex) {
        String revision = jobId != null ? jobId.toString() : UUID.randomUUID().toString();
        String key = repositorySlug + ":" + revision + ":" + filePath + ":" + chunkIndex;
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * Line-aware chunk ready for vector upsert and {@code code_chunks} persistence.
     */
    public record CodeChunkDatum(
            String vectorId,
            int chunkIndex,
            String symbolName,
            SymbolKind symbolKind,
            String language,
            int startLine,
            int endLine,
            String contentHash,
            boolean isTest,
            int tokenEstimate,
            String content
    ) {
    }
}
