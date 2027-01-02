package com.codearcheologist.service;

import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.ingestion.AdaptiveBackoffRunner;
import com.codearcheologist.ingestion.ExtractedFile;
import com.codearcheologist.ingestion.ExtractionResult;
import com.codearcheologist.ingestion.ExtractionWarning;
import com.codearcheologist.model.CodeChunkRecord;
import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.IngestionJobWarning;
import com.codearcheologist.model.IngestionWarningCode;
import com.codearcheologist.model.RepositoryFileSnapshot;
import com.codearcheologist.model.RepositoryStatus;
import com.codearcheologist.model.SymbolKind;
import com.codearcheologist.repository.CodeChunkRecordRepository;
import com.codearcheologist.repository.IndexedRepositoryRepository;
import com.codearcheologist.repository.IngestionJobRepository;
import com.codearcheologist.repository.IngestionJobWarningRepository;
import com.codearcheologist.repository.RepositoryFileSnapshotRepository;
import com.codearcheologist.vector.CodeVectorIndex;
import com.codearcheologist.vector.VectorChunk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RepositoryIndexingServiceTest {

    @Mock
    private GitHubRepositoryService gitHubRepositoryService;

    @Mock
    private GitHubContentService gitHubContentService;

    @Mock
    private CodeVectorIndex vectorIndex;

    @Mock
    private IndexedRepositoryRepository repositoryRepository;

    @Mock
    private IngestionJobRepository jobRepository;

    @Mock
    private IngestionJobWarningRepository warningRepository;

    @Mock
    private RepositoryFileSnapshotRepository fileSnapshotRepository;

    @Mock
    private CodeChunkRecordRepository chunkRepository;

    @Captor
    private ArgumentCaptor<List<VectorChunk>> vectorChunksCaptor;

    @Captor
    private ArgumentCaptor<List<String>> deleteIdsCaptor;

    @Captor
    private ArgumentCaptor<List<CodeChunkRecord>> savedChunksCaptor;

    @Captor
    private ArgumentCaptor<List<IngestionJobWarning>> savedWarningsCaptor;

    private CodeChunkingService chunkingService;
    private AdaptiveBackoffRunner backoffRunner;
    private RepositoryIndexingService service;

    @BeforeEach
    void setUp() {
        PlatformTransactionManager txManager = new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };
        chunkingService = new CodeChunkingService();
        backoffRunner = new AdaptiveBackoffRunner(
                2, 10, 100, d -> {}, () -> 0.5, Clock.fixed(Instant.parse("2027-01-02T12:00:00Z"), ZoneOffset.UTC)
        );
        service = new RepositoryIndexingService(
                gitHubRepositoryService,
                gitHubContentService,
                chunkingService,
                vectorIndex,
                backoffRunner,
                repositoryRepository,
                jobRepository,
                warningRepository,
                fileSnapshotRepository,
                chunkRepository,
                new TransactionTemplate(txManager),
                2
        );

        lenient().when(repositoryRepository.save(any(IndexedRepository.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        lenient().when(jobRepository.save(any(IngestionJob.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        lenient().when(fileSnapshotRepository.save(any(RepositoryFileSnapshot.class)))
                .thenAnswer(inv -> {
                    RepositoryFileSnapshot s = inv.getArgument(0);
                    if (s.getId() == null) {
                        ReflectionTestUtils.setField(s, "id", UUID.randomUUID());
                    }
                    return s;
                });
        lenient().when(chunkRepository.saveAll(anyList()))
                .thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void shortCircuitsWhenCommitShaUnchangedAndForceReindexFalse() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", "abcdef1234567", Instant.now().minusSeconds(300));
        repo.setTotalFiles(12);
        repo.setTotalChunks(30);
        repo.setStatus(RepositoryStatus.INDEXING);

        IngestionJob job = job(jobId, repo, false);

        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(gitHubRepositoryService.getRepositoryMetadata("https://github.com/Owner/Repo"))
                .thenReturn(new GitHubRepositoryService.GitHubRepoMetadata("main", "abcdef1234567"));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByFinishedAtDesc(any(), any()))
                .thenReturn(Optional.empty());

        service.executeJob(jobId);

        assertThat(job.getStatus()).isEqualTo(IngestionJobStatus.READY);
        assertThat(job.getPhase()).isEqualTo("DONE");
        assertThat(job.getFilesUnchanged()).isEqualTo(12);
        assertThat(job.getFilesProcessed()).isZero();
        assertThat(job.getChunksIndexed()).isZero();
        assertThat(job.getFinishedAt()).isNotNull();
        assertThat(repo.getStatus()).isEqualTo(RepositoryStatus.READY);

        verifyNoInteractions(gitHubContentService, vectorIndex);
    }

    @Test
    void incrementalDiffHandlesNewUnchangedModifiedAndDeletedFilesInSafeOrder() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", "1111111", Instant.now().minusSeconds(300));
        IngestionJob job = job(jobId, repo, false);

        RepositoryFileSnapshot unchangedSnap = snapshot(repo, "src/Unchanged.java", "1".repeat(64), "class Unchanged {}");
        RepositoryFileSnapshot modifiedSnap = snapshot(repo, "src/Modified.java", "2".repeat(64), "class Old {}");
        RepositoryFileSnapshot deletedSnap = snapshot(repo, "src/Deleted.java", "3".repeat(64), "class Deleted {}");

        CodeChunkRecord oldModChunk = chunkRecord(repo, modifiedSnap, "old-mod-vec-1");
        CodeChunkRecord oldDelChunk = chunkRecord(repo, deletedSnap, "old-del-vec-1");

        ExtractedFile unchangedExt = new ExtractedFile("src/Unchanged.java", "class Unchanged {}", 18, 1, "1".repeat(64), false);
        ExtractedFile modifiedExt = new ExtractedFile("src/Modified.java", "class New {}", 12, 1, "9".repeat(64), false);
        ExtractedFile addedExt = new ExtractedFile("src/Added.java", "class Added {}", 14, 1, "8".repeat(64), true);

        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(gitHubRepositoryService.getRepositoryMetadata("https://github.com/Owner/Repo"))
                .thenReturn(new GitHubRepositoryService.GitHubRepoMetadata("main", "2222222"));
        when(gitHubContentService.fetchAndExtract("Owner", "Repo", "2222222"))
                .thenReturn(new ExtractionResult(List.of(unchangedExt, modifiedExt, addedExt), List.of(), 1, false));
        when(fileSnapshotRepository.findByRepositoryIdOrderByPathAsc(repoId))
                .thenReturn(List.of(unchangedSnap, modifiedSnap, deletedSnap));
        when(chunkRepository.findByFileIdIn(any()))
                .thenReturn(List.of(oldModChunk, oldDelChunk));
        when(fileSnapshotRepository.findAllById(List.of(modifiedSnap.getId())))
                .thenReturn(List.of(modifiedSnap));
        when(fileSnapshotRepository.findAllById(List.of(unchangedSnap.getId())))
                .thenReturn(List.of(unchangedSnap));
        when(fileSnapshotRepository.countByRepositoryId(repoId)).thenReturn(3L);
        when(chunkRepository.countByRepositoryId(repoId)).thenReturn(3L);

        service.executeJob(jobId);

        // Verify exact ordering: upsert new vectors -> delete & flush DB -> save DB -> delete stale vectors
        InOrder order = inOrder(vectorIndex, chunkRepository, fileSnapshotRepository);
        order.verify(vectorIndex).upsert(vectorChunksCaptor.capture());
        order.verify(chunkRepository).deleteByFileIdIn(List.of(modifiedSnap.getId()));
        order.verify(chunkRepository).deleteByFileIdIn(List.of(deletedSnap.getId()));
        order.verify(chunkRepository).flush();
        order.verify(fileSnapshotRepository).deleteAllById(List.of(deletedSnap.getId()));
        order.verify(fileSnapshotRepository).flush();
        order.verify(chunkRepository).saveAll(savedChunksCaptor.capture());
        order.verify(vectorIndex).deleteByIds(deleteIdsCaptor.capture());

        List<VectorChunk> upserted = vectorChunksCaptor.getValue();
        assertThat(upserted).hasSize(2); // modified + added only; unchanged skipped!
        assertThat(upserted.stream().map(VectorChunk::filePath))
                .containsExactlyInAnyOrder("src/Modified.java", "src/Added.java");

        Set<String> newVectorIds = upserted.stream().map(VectorChunk::id).collect(Collectors.toSet());
        List<String> deletedVectorIds = deleteIdsCaptor.getValue();
        assertThat(deletedVectorIds).containsExactlyInAnyOrder("old-mod-vec-1", "old-del-vec-1");
        assertThat(newVectorIds).doesNotContainAnyElementsOf(deletedVectorIds);

        assertThat(unchangedSnap.getCommitSha()).isEqualTo("2222222");
        assertThat(modifiedSnap.getContentHash()).isEqualTo("9".repeat(64));
        assertThat(savedChunksCaptor.getValue()).hasSize(2);

        assertThat(job.getStatus()).isEqualTo(IngestionJobStatus.READY);
        assertThat(job.getPhase()).isEqualTo("DONE");
        assertThat(job.getFilesDiscovered()).isEqualTo(4);
        assertThat(job.getFilesSkipped()).isEqualTo(1);
        assertThat(job.getFilesUnchanged()).isEqualTo(1);
        assertThat(job.getFilesProcessed()).isEqualTo(2);
        assertThat(job.getChunksTotal()).isEqualTo(2);
        assertThat(job.getChunksIndexed()).isEqualTo(2);
        assertThat(job.getVectorsDeleted()).isEqualTo(2);
        assertThat(job.getWarningCount()).isZero();

        assertThat(repo.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(repo.getLatestCommitSha()).isEqualTo("2222222");
        assertThat(repo.getTotalFiles()).isEqualTo(3);
        assertThat(repo.getTotalChunks()).isEqualTo(3);
    }

    @Test
    void forceReindexBypassesShaShortCircuitAndReplacesVectorsWithDisjointIds() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", "abcdef1", Instant.now().minusSeconds(60));
        IngestionJob job = job(jobId, repo, true);

        RepositoryFileSnapshot existingSnap = snapshot(repo, "src/App.java", "1".repeat(64), "class App {}");
        CodeChunkRecord oldChunk = chunkRecord(repo, existingSnap, "old-vec-same-sha");
        ExtractedFile sameFile = new ExtractedFile("src/App.java", "class App {}", 12, 1, "1".repeat(64), false);

        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(gitHubRepositoryService.getRepositoryMetadata("https://github.com/Owner/Repo"))
                .thenReturn(new GitHubRepositoryService.GitHubRepoMetadata("main", "abcdef1"));
        when(gitHubContentService.fetchAndExtract("Owner", "Repo", "abcdef1"))
                .thenReturn(new ExtractionResult(List.of(sameFile), List.of(), 0, false));
        when(fileSnapshotRepository.findByRepositoryIdOrderByPathAsc(repoId))
                .thenReturn(List.of(existingSnap));
        when(chunkRepository.findByFileIdIn(any())).thenReturn(List.of(oldChunk));
        when(fileSnapshotRepository.findAllById(List.of(existingSnap.getId()))).thenReturn(List.of(existingSnap));
        when(fileSnapshotRepository.countByRepositoryId(repoId)).thenReturn(1L);
        when(chunkRepository.countByRepositoryId(repoId)).thenReturn(1L);

        service.executeJob(jobId);

        verify(vectorIndex).upsert(vectorChunksCaptor.capture());
        verify(vectorIndex).deleteByIds(deleteIdsCaptor.capture());

        String newVecId = vectorChunksCaptor.getValue().get(0).id();
        assertThat(newVecId).isNotEqualTo("old-vec-same-sha");
        assertThat(deleteIdsCaptor.getValue()).containsExactly("old-vec-same-sha");
        assertThat(job.getStatus()).isEqualTo(IngestionJobStatus.READY);
        assertThat(job.getFilesProcessed()).isEqualTo(1);
        assertThat(job.getFilesUnchanged()).isZero();
    }

    @Test
    void persistsExtractionAndEmbedRetryWarningsAndFinishesCompletedWithWarnings() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", null, null);
        IngestionJob job = job(jobId, repo, false);

        ExtractedFile f1 = new ExtractedFile("src/A.java", "class A {}", 10, 1, "1".repeat(64), false);
        ExtractionWarning capWarning = new ExtractionWarning(
                null, IngestionWarningCode.FILE_CAP_REACHED, "Cap reached"
        );

        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(gitHubRepositoryService.getRepositoryMetadata("https://github.com/Owner/Repo"))
                .thenReturn(new GitHubRepositoryService.GitHubRepoMetadata("main", "aaaa111"));
        when(gitHubContentService.fetchAndExtract("Owner", "Repo", "aaaa111"))
                .thenReturn(new ExtractionResult(List.of(f1), List.of(capWarning), 5, true));
        when(fileSnapshotRepository.findByRepositoryIdOrderByPathAsc(repoId)).thenReturn(List.of());
        when(fileSnapshotRepository.countByRepositoryId(repoId)).thenReturn(1L);
        when(chunkRepository.countByRepositoryId(repoId)).thenReturn(1L);

        doThrow(new ApiException(ErrorCode.VECTOR_STORE_ERROR, "429 rate limit exceeded"))
                .doNothing()
                .when(vectorIndex).upsert(anyList());

        service.executeJob(jobId);

        verify(vectorIndex, times(2)).upsert(anyList());
        verify(warningRepository).saveAll(savedWarningsCaptor.capture());
        assertThat(savedWarningsCaptor.getValue())
                .extracting(IngestionJobWarning::getCode)
                .containsExactly(IngestionWarningCode.FILE_CAP_REACHED);

        ArgumentCaptor<IngestionJobWarning> singleWarningCaptor =
                ArgumentCaptor.forClass(IngestionJobWarning.class);
        verify(warningRepository).save(singleWarningCaptor.capture());
        assertThat(singleWarningCaptor.getValue().getCode()).isEqualTo(IngestionWarningCode.EMBED_RETRY);

        assertThat(job.getStatus()).isEqualTo(IngestionJobStatus.COMPLETED_WITH_WARNINGS);
        assertThat(job.isTruncated()).isTrue();
        assertThat(job.getWarningCount()).isEqualTo(2);
        assertThat(repo.getStatus()).isEqualTo(RepositoryStatus.COMPLETED_WITH_WARNINGS);
        assertThat(repo.isTruncated()).isTrue();
    }

    @Test
    void upsertFailureNeverDeletesStaleVectorsOrExistingRowsAndRestoresRepoStatus() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", "1111111", Instant.now().minusSeconds(60));
        IngestionJob job = job(jobId, repo, false);

        RepositoryFileSnapshot oldSnap = snapshot(repo, "src/App.java", "1".repeat(64), "class Old {}");
        CodeChunkRecord oldChunk = chunkRecord(repo, oldSnap, "old-vec-must-survive");
        ExtractedFile updated = new ExtractedFile("src/App.java", "class New {}", 12, 1, "2".repeat(64), false);

        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(gitHubRepositoryService.getRepositoryMetadata("https://github.com/Owner/Repo"))
                .thenReturn(new GitHubRepositoryService.GitHubRepoMetadata("main", "2222222"));
        when(gitHubContentService.fetchAndExtract("Owner", "Repo", "2222222"))
                .thenReturn(new ExtractionResult(List.of(updated), List.of(), 0, false));
        when(fileSnapshotRepository.findByRepositoryIdOrderByPathAsc(repoId)).thenReturn(List.of(oldSnap));
        when(chunkRepository.findByFileIdIn(any())).thenReturn(List.of(oldChunk));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByFinishedAtDesc(any(), any()))
                .thenReturn(Optional.empty());

        doThrow(new ApiException(ErrorCode.VECTOR_STORE_ERROR, "non-retryable failure", new IllegalStateException("fatal")))
                .when(vectorIndex).upsert(anyList());

        service.executeJob(jobId);

        verify(vectorIndex, never()).deleteByIds(anyList());
        verify(chunkRepository, never()).deleteByFileIdIn(any(Collection.class));
        verify(fileSnapshotRepository, never()).deleteAllById(any());
        verify(fileSnapshotRepository, never()).save(any());

        assertThat(job.getStatus()).isEqualTo(IngestionJobStatus.FAILED);
        assertThat(job.getPhase()).isEqualTo("FAILED");
        assertThat(job.getErrorMessage()).isNotBlank();
        assertThat(repo.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(repo.getLatestCommitSha()).isEqualTo("1111111");
    }

    @Test
    void emptyExtractedRepositoryFailsJobWithoutCallingVectorIndex() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", null, null);
        IngestionJob job = job(jobId, repo, false);

        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(gitHubRepositoryService.getRepositoryMetadata("https://github.com/Owner/Repo"))
                .thenReturn(new GitHubRepositoryService.GitHubRepoMetadata("main", "aaaa111"));
        when(gitHubContentService.fetchAndExtract("Owner", "Repo", "aaaa111"))
                .thenReturn(new ExtractionResult(List.of(), List.of(), 4, false));

        service.executeJob(jobId);

        assertThat(job.getStatus()).isEqualTo(IngestionJobStatus.FAILED);
        assertThat(job.getErrorMessage()).contains("No supported source files");
        assertThat(repo.getStatus()).isEqualTo(RepositoryStatus.FAILED);
        verifyNoInteractions(vectorIndex);
    }

    @Test
    void staleDeleteFailureAfterCommitMarksJobFailedAndKeepsRepoQueryReadyWithWarnings() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", "1111111", Instant.now().minusSeconds(60));
        IngestionJob job = job(jobId, repo, false);

        RepositoryFileSnapshot deletedSnap = snapshot(repo, "src/Old.java", "1".repeat(64), "class Old {}");
        CodeChunkRecord oldChunk = chunkRecord(repo, deletedSnap, "stale-vec-99");
        ExtractedFile added = new ExtractedFile("src/New.java", "class New {}", 12, 1, "2".repeat(64), false);

        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(gitHubRepositoryService.getRepositoryMetadata("https://github.com/Owner/Repo"))
                .thenReturn(new GitHubRepositoryService.GitHubRepoMetadata("main", "2222222"));
        when(gitHubContentService.fetchAndExtract("Owner", "Repo", "2222222"))
                .thenReturn(new ExtractionResult(List.of(added), List.of(), 0, false));
        when(fileSnapshotRepository.findByRepositoryIdOrderByPathAsc(repoId)).thenReturn(List.of(deletedSnap));
        when(chunkRepository.findByFileIdIn(any())).thenReturn(List.of(oldChunk));
        when(fileSnapshotRepository.countByRepositoryId(repoId)).thenReturn(1L);
        when(chunkRepository.countByRepositoryId(repoId)).thenReturn(1L);

        doThrow(new ApiException(ErrorCode.VECTOR_STORE_ERROR, "delete failed", new IllegalStateException("fatal")))
                .when(vectorIndex).deleteByIds(anyList());

        service.executeJob(jobId);

        assertThat(job.getStatus()).isEqualTo(IngestionJobStatus.FAILED);
        assertThat(job.getErrorMessage()).contains("Stale vector cleanup failed");
        assertThat(repo.getStatus()).isEqualTo(RepositoryStatus.COMPLETED_WITH_WARNINGS);
        assertThat(repo.getLatestCommitSha()).isEqualTo("2222222");
    }

    @Test
    void githubRateLimitFailureMarksJobFailedWithSafeMessage() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", null, null);
        IngestionJob job = job(jobId, repo, false);

        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(gitHubRepositoryService.getRepositoryMetadata("https://github.com/Owner/Repo"))
                .thenThrow(new ApiException(ErrorCode.GITHUB_RATE_LIMITED, "GitHub API rate limit exceeded."));

        service.executeJob(jobId);

        assertThat(job.getStatus()).isEqualTo(IngestionJobStatus.FAILED);
        assertThat(job.getErrorMessage()).isEqualTo("GitHub API rate limit exceeded.");
        assertThat(repo.getStatus()).isEqualTo(RepositoryStatus.FAILED);
        verifyNoInteractions(gitHubContentService, vectorIndex);
    }

    @Test
    void missingJobIdReturnsQuietly() {
        UUID missingId = UUID.randomUUID();
        when(jobRepository.findById(missingId)).thenReturn(Optional.empty());

        service.executeJob(missingId);

        verifyNoInteractions(gitHubRepositoryService, gitHubContentService, vectorIndex);
    }

    @Test
    void batchesEmbeddingUpsertsAccordingToConfiguredBatchSize() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", null, null);
        IngestionJob job = job(jobId, repo, false);

        List<ExtractedFile> files = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            files.add(new ExtractedFile("src/F" + i + ".java", "class F" + i + " {}", 11, 1,
                    String.valueOf(i).repeat(64), false));
        }

        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(gitHubRepositoryService.getRepositoryMetadata("https://github.com/Owner/Repo"))
                .thenReturn(new GitHubRepositoryService.GitHubRepoMetadata("main", "cccc111"));
        when(gitHubContentService.fetchAndExtract("Owner", "Repo", "cccc111"))
                .thenReturn(new ExtractionResult(files, List.of(), 0, false));
        when(fileSnapshotRepository.findByRepositoryIdOrderByPathAsc(repoId)).thenReturn(List.of());
        when(fileSnapshotRepository.countByRepositoryId(repoId)).thenReturn(5L);
        when(chunkRepository.countByRepositoryId(repoId)).thenReturn(5L);

        service.executeJob(jobId);

        // embedBatchSize is 2 in setUp -> 3 batches (2, 2, 1)
        verify(vectorIndex, times(3)).upsert(vectorChunksCaptor.capture());
        assertThat(vectorChunksCaptor.getAllValues().stream().map(List::size))
                .containsExactly(2, 2, 1);
        assertThat(job.getChunksIndexed()).isEqualTo(5);
    }

    @Test
    void doesNotShortCircuitWhenLastFinishedJobFailedAtSameCommitSha() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository repo = repo(repoId, "owner/repo", "abcdef1234567", Instant.now().minusSeconds(60));
        IngestionJob failedPrev = job(UUID.randomUUID(), repo, false);
        failedPrev.setStatus(IngestionJobStatus.FAILED);
        failedPrev.setTargetCommitSha("abcdef1234567");

        IngestionJob job = job(jobId, repo, false);
        ExtractedFile file = new ExtractedFile("src/App.java", "class App {}", 12, 1, "1".repeat(64), false);

        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        when(jobRepository.findFirstByRepositoryIdAndStatusNotInOrderByFinishedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(Optional.of(failedPrev));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(gitHubRepositoryService.getRepositoryMetadata("https://github.com/Owner/Repo"))
                .thenReturn(new GitHubRepositoryService.GitHubRepoMetadata("main", "abcdef1234567"));
        when(gitHubContentService.fetchAndExtract("Owner", "Repo", "abcdef1234567"))
                .thenReturn(new ExtractionResult(List.of(file), List.of(), 0, false));
        when(fileSnapshotRepository.findByRepositoryIdOrderByPathAsc(repoId)).thenReturn(List.of());
        when(fileSnapshotRepository.countByRepositoryId(repoId)).thenReturn(1L);
        when(chunkRepository.countByRepositoryId(repoId)).thenReturn(1L);

        service.executeJob(jobId);

        verify(gitHubContentService).fetchAndExtract("Owner", "Repo", "abcdef1234567");
        verify(vectorIndex).upsert(anyList());
        assertThat(job.getStatus()).isEqualTo(IngestionJobStatus.READY);
    }

    @Test
    void sanitizesAndBoundsErrorMessagesIncludingBearerTokensAndApiKeys() {
        String sanitized = RepositoryIndexingService.sanitizeErrorMessage(
                "Upstream failed\nAuthorization: Bearer super-secret-jwt-123\napi_key=mykey123 ghp_1234567890abcdef"
        );
        assertThat(sanitized)
                .doesNotContain("super-secret-jwt-123")
                .doesNotContain("mykey123")
                .doesNotContain("ghp_1234567890abcdef")
                .doesNotContain("\n")
                .contains("[REDACTED]");

        String longMsg = "x".repeat(700);
        String bounded = RepositoryIndexingService.sanitizeErrorMessage(longMsg);
        assertThat(bounded).hasSize(500).endsWith("...");
    }

    private static IndexedRepository repo(UUID id, String slug, String commitSha, Instant lastIndexedAt) {
        String[] parts = slug.split("/");
        IndexedRepository repo = new IndexedRepository(
                slug, "Owner", "Repo", "https://github.com/Owner/Repo", "main"
        );
        ReflectionTestUtils.setField(repo, "id", id);
        repo.setLatestCommitSha(commitSha);
        repo.setLastIndexedAt(lastIndexedAt);
        return repo;
    }

    private static IngestionJob job(UUID id, IndexedRepository repo, boolean forceReindex) {
        IngestionJob job = new IngestionJob(repo, forceReindex);
        ReflectionTestUtils.setField(job, "id", id);
        job.setStatus(IngestionJobStatus.QUEUED);
        return job;
    }

    private static RepositoryFileSnapshot snapshot(
            IndexedRepository repo, String path, String contentHash, String content
    ) {
        RepositoryFileSnapshot snap = new RepositoryFileSnapshot(
                repo, path, "java", "UNCLASSIFIED", contentHash, 1, content.length(), false, content, "1111111"
        );
        ReflectionTestUtils.setField(snap, "id", UUID.randomUUID());
        return snap;
    }

    private static CodeChunkRecord chunkRecord(
            IndexedRepository repo, RepositoryFileSnapshot snap, String vectorId
    ) {
        return new CodeChunkRecord(
                repo, snap, vectorId, 0, null, SymbolKind.BLOCK,
                "java", 1, 1, snap.getContentHash(), false, 10, snap.getContent()
        );
    }
}
