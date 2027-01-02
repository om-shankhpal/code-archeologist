package com.codearcheologist.ingestion;

import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.RepositoryStatus;
import com.codearcheologist.repository.IndexedRepositoryRepository;
import com.codearcheologist.repository.IngestionJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IngestionRecoveryRunnerTest {

    @Mock
    private IngestionJobRepository jobRepository;

    @Mock
    private IndexedRepositoryRepository repositoryRepository;

    private IngestionRecoveryRunner runner;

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
        runner = new IngestionRecoveryRunner(
                jobRepository, repositoryRepository, new TransactionTemplate(txManager)
        );
    }

    @Test
    void doesNothingWhenNoOrphanedActiveJobsExist() {
        when(jobRepository.findByStatusIn(IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(List.of());

        runner.onApplicationReady();

        verify(jobRepository).findByStatusIn(IngestionJobStatus.ACTIVE_STATUSES);
        verifyNoInteractions(repositoryRepository);
    }

    @Test
    void marksOrphanedJobsFailedAndRestoresParentRepositoryStatuses() {
        UUID neverIndexedRepoId = UUID.randomUUID();
        IndexedRepository neverIndexedRepo = repoWithId(neverIndexedRepoId, "a/new");
        neverIndexedRepo.setStatus(RepositoryStatus.INDEXING);
        IngestionJob queuedJob = new IngestionJob(neverIndexedRepo, false);
        queuedJob.setStatus(IngestionJobStatus.QUEUED);

        UUID readyRepoId = UUID.randomUUID();
        IndexedRepository readyRepo = repoWithId(readyRepoId, "b/ready");
        readyRepo.setStatus(RepositoryStatus.INDEXING);
        readyRepo.setLatestCommitSha("1111111");
        readyRepo.setLastIndexedAt(Instant.now().minusSeconds(60));
        IngestionJob fetchingJob = new IngestionJob(readyRepo, false);
        fetchingJob.setStatus(IngestionJobStatus.FETCHING);

        UUID warnedRepoId = UUID.randomUUID();
        IndexedRepository warnedRepo = repoWithId(warnedRepoId, "c/warned");
        warnedRepo.setStatus(RepositoryStatus.INDEXING);
        warnedRepo.setLatestCommitSha("2222222");
        warnedRepo.setLastIndexedAt(Instant.now().minusSeconds(60));
        IngestionJob indexingJob = new IngestionJob(warnedRepo, false);
        indexingJob.setStatus(IngestionJobStatus.INDEXING);
        IngestionJob priorWarnedJob = new IngestionJob(warnedRepo, false);
        priorWarnedJob.setStatus(IngestionJobStatus.COMPLETED_WITH_WARNINGS);

        when(jobRepository.findByStatusIn(IngestionJobStatus.ACTIVE_STATUSES))
                .thenReturn(List.of(queuedJob, fetchingJob, indexingJob));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByFinishedAtDesc(eq(readyRepoId), any()))
                .thenReturn(Optional.empty());
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByFinishedAtDesc(eq(warnedRepoId), any()))
                .thenReturn(Optional.of(priorWarnedJob));

        int recovered = runner.recoverOrphanedJobs();

        assertThat(recovered).isEqualTo(3);

        for (IngestionJob job : List.of(queuedJob, fetchingJob, indexingJob)) {
            assertThat(job.getStatus()).isEqualTo(IngestionJobStatus.FAILED);
            assertThat(job.getPhase()).isEqualTo("INTERRUPTED");
            assertThat(job.getErrorMessage()).isEqualTo(IngestionRecoveryRunner.ORPHAN_ERROR_MESSAGE);
            assertThat(job.getFinishedAt()).isNotNull();
        }

        assertThat(neverIndexedRepo.getStatus()).isEqualTo(RepositoryStatus.FAILED);
        assertThat(readyRepo.getStatus()).isEqualTo(RepositoryStatus.READY);
        assertThat(warnedRepo.getStatus()).isEqualTo(RepositoryStatus.COMPLETED_WITH_WARNINGS);

        verify(repositoryRepository).save(neverIndexedRepo);
        verify(repositoryRepository).save(readyRepo);
        verify(repositoryRepository).save(warnedRepo);
    }

    @Test
    @SuppressWarnings("unchecked")
    void skipsRecoveryGracefullyWhenPersistenceBeansAreUnavailable() {
        ObjectProvider<IngestionJobRepository> emptyJobRepo = org.mockito.Mockito.mock(ObjectProvider.class);
        ObjectProvider<IndexedRepositoryRepository> emptyRepoRepo = org.mockito.Mockito.mock(ObjectProvider.class);
        ObjectProvider<PlatformTransactionManager> emptyTxManager = org.mockito.Mockito.mock(ObjectProvider.class);

        IngestionRecoveryRunner offlineRunner = new IngestionRecoveryRunner(
                emptyJobRepo, emptyRepoRepo, emptyTxManager
        );

        assertThat(offlineRunner.recoverOrphanedJobs()).isZero();
        offlineRunner.onApplicationReady();
    }

    private static IndexedRepository repoWithId(UUID id, String slug) {
        String[] parts = slug.split("/");
        IndexedRepository repo = new IndexedRepository(
                slug, parts[0], parts[1], "https://github.com/" + slug, "main"
        );
        ReflectionTestUtils.setField(repo, "id", id);
        return repo;
    }
}
