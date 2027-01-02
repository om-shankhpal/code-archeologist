package com.codearcheologist.service;

import com.codearcheologist.ingestion.ExtractedFile;
import com.codearcheologist.model.SymbolKind;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CodeChunkingServiceTest {

    @Test
    void chunksOnLineAndBlankLineBoundariesWithValidLineBoundsAndMetadata() {
        CodeChunkingService service = new CodeChunkingService(80, 20);
        String content = String.join("\n",
                "package com.example;",
                "",
                "public class Alpha {",
                "    public int add(int a, int b) {",
                "        return a + b;",
                "    }",
                "",
                "    public int sub(int a, int b) {",
                "        return a - b;",
                "    }",
                "}"
        );
        ExtractedFile file = new ExtractedFile(
                "src/main/Alpha.java", content, content.getBytes(StandardCharsets.UTF_8).length,
                11, "a".repeat(64), false
        );

        UUID jobId = UUID.randomUUID();
        List<CodeChunkingService.CodeChunkDatum> chunks =
                service.chunkFile(file, "owner/repo", jobId, "java");

        assertThat(chunks.size()).isGreaterThanOrEqualTo(2);
        for (int i = 0; i < chunks.size(); i++) {
            CodeChunkingService.CodeChunkDatum chunk = chunks.get(i);
            assertThat(chunk.chunkIndex()).isEqualTo(i);
            assertThat(chunk.vectorId()).isNotBlank();
            assertThat(chunk.symbolKind()).isEqualTo(SymbolKind.BLOCK);
            assertThat(chunk.symbolName()).isNull();
            assertThat(chunk.language()).isEqualTo("java");
            assertThat(chunk.startLine()).isGreaterThanOrEqualTo(1);
            assertThat(chunk.endLine()).isGreaterThanOrEqualTo(chunk.startLine()).isLessThanOrEqualTo(11);
            assertThat(chunk.contentHash()).hasSize(64);
            assertThat(chunk.tokenEstimate()).isGreaterThan(0);
            assertThat(chunk.content()).isNotBlank();
            assertThat(chunk.isTest()).isFalse();
        }
        assertThat(chunks.get(0).startLine()).isEqualTo(1);
        assertThat(chunks.get(chunks.size() - 1).endLine()).isEqualTo(11);
        assertThat(chunks.stream().map(CodeChunkingService.CodeChunkDatum::vectorId).distinct())
                .hasSize(chunks.size());
    }

    @Test
    void assignsDistinctVectorIdsAcrossDifferentJobRevisions() {
        CodeChunkingService service = new CodeChunkingService();
        String content = "public class A {}\n";
        ExtractedFile file = new ExtractedFile(
                "src/A.java", content, content.length(), 1, "b".repeat(64), true
        );

        List<CodeChunkingService.CodeChunkDatum> firstRun =
                service.chunkFile(file, "owner/repo", UUID.randomUUID(), null);
        List<CodeChunkingService.CodeChunkDatum> secondRun =
                service.chunkFile(file, "owner/repo", UUID.randomUUID(), null);

        assertThat(firstRun).hasSize(1);
        assertThat(secondRun).hasSize(1);
        assertThat(firstRun.get(0).vectorId()).isNotEqualTo(secondRun.get(0).vectorId());
        assertThat(firstRun.get(0).isTest()).isTrue();
        assertThat(firstRun.get(0).language()).isEqualTo("java");
    }

    @Test
    void keepsSingleOversizedLineIntactWithExactLineNumber() {
        CodeChunkingService service = new CodeChunkingService(40, 10);
        String longLine = "x".repeat(120);
        String content = longLine + "\nshort\n";
        ExtractedFile file = new ExtractedFile(
                "src/long.txt", content, content.length(), 2, "c".repeat(64), false
        );

        List<CodeChunkingService.CodeChunkDatum> chunks =
                service.chunkFile(file, "owner/repo", UUID.randomUUID(), null);

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).startLine()).isEqualTo(1);
        assertThat(chunks.get(0).endLine()).isEqualTo(1);
        assertThat(chunks.get(0).content()).isEqualTo(longLine);
        assertThat(chunks.get(1).startLine()).isEqualTo(2);
        assertThat(chunks.get(1).endLine()).isEqualTo(2);
        assertThat(chunks.get(1).content()).isEqualTo("short");
    }

    @Test
    void doesNotDuplicateOversizedOverlapLineIntoStandaloneChunk() {
        CodeChunkingService service = new CodeChunkingService(40, 10);
        String line1 = "short";
        String line2 = "y".repeat(30); // larger than overlapChars (10), fits with line1 in 40 chars
        String line3 = "z".repeat(20);
        String content = String.join("\n", line1, line2, line3);
        ExtractedFile file = new ExtractedFile(
                "src/overlap.txt", content, content.length(), 3, "e".repeat(64), false
        );

        List<CodeChunkingService.CodeChunkDatum> chunks =
                service.chunkFile(file, "owner/repo", UUID.randomUUID(), null);

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).startLine()).isEqualTo(1);
        assertThat(chunks.get(0).endLine()).isEqualTo(2);
        assertThat(chunks.get(1).startLine()).isEqualTo(3);
        assertThat(chunks.get(1).endLine()).isEqualTo(3);
        assertThat(chunks.get(1).content()).isEqualTo(line3);
    }

    @Test
    void returnsEmptyListForNullOrBlankFiles() {
        CodeChunkingService service = new CodeChunkingService();
        assertThat(service.chunkFile(null, "owner/repo", UUID.randomUUID(), null)).isEmpty();
        ExtractedFile blank = new ExtractedFile("a.txt", "   \n  ", 6, 2, "d".repeat(64), false);
        assertThat(service.chunkFile(blank, "owner/repo", UUID.randomUUID(), null)).isEmpty();
    }

    @Test
    void detectsLanguagesFromPathsAndSpecialFilenames() {
        assertThat(CodeChunkingService.detectLanguage("src/App.java")).isEqualTo("java");
        assertThat(CodeChunkingService.detectLanguage("web/index.tsx")).isEqualTo("typescript");
        assertThat(CodeChunkingService.detectLanguage("web/util.mjs")).isEqualTo("javascript");
        assertThat(CodeChunkingService.detectLanguage("app/main.py")).isEqualTo("python");
        assertThat(CodeChunkingService.detectLanguage("cmd/server.go")).isEqualTo("go");
        assertThat(CodeChunkingService.detectLanguage("db/V1.sql")).isEqualTo("sql");
        assertThat(CodeChunkingService.detectLanguage("Dockerfile")).isEqualTo("dockerfile");
        assertThat(CodeChunkingService.detectLanguage("go.mod")).isEqualTo("go");
        assertThat(CodeChunkingService.detectLanguage("unknown.bin")).isEqualTo("text");
    }

    @Test
    @SuppressWarnings("deprecation")
    void legacyChunkFilesMethodRemainsCompatibleForV1Callers() {
        CodeChunkingService service = new CodeChunkingService();
        List<Document> docs = service.chunkFiles(
                List.of(new RepositoryIngestionService.RepositoryFile("src/App.java", "class App {}")),
                "https://github.com/Owner/Repo"
        );
        assertThat(docs).hasSize(1);
        assertThat(docs.get(0).getMetadata())
                .containsEntry("filePath", "src/App.java")
                .containsEntry("chunkIndex", 0)
                .containsEntry("repositoryUrl", "https://github.com/Owner/Repo");
    }
}
