package com.codearcheologist.ingestion;

import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.IngestionJobWarning;
import com.codearcheologist.model.IngestionWarningCode;
import com.codearcheologist.model.RepositoryStatus;
import com.codearcheologist.repository.IndexedRepositoryRepository;
import com.codearcheologist.repository.IngestionJobRepository;
import com.codearcheologist.repository.IngestionJobWarningRepository;
import com.codearcheologist.service.RepositoryIndexingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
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
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IngestionJobOrchestratorTest {

    @Mock
    private IndexedRepositoryRepository repositoryRepository;

    @Mock
    private IngestionJobRepository jobRepository;

    @Mock
    private IngestionJobWarningRepository warningRepository;

    @Mock
    private RepositoryIndexingService indexingService;

    @Mock
    private Executor executor;

    private TransactionTemplate transactionTemplate;
    private IngestionJobOrchestrator orchestrator;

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
        transactionTemplate = new TransactionTemplate(txManager);
        orchestrator = new IngestionJobOrchestrator(
                repositoryRepository,
                jobRepository,
                warningRepository,
                indexingService,
                executor,
                transactionTemplate
        );
    }

    @Test
    void enqueueCreatesRepositoryAndJobAndDispatchesAsyncExecution() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository savedRepo = repoWithId(repoId, "owner/repo", "Owner", "Repo");

        when(repositoryRepository.findBySlug("owner/repo")).thenReturn(Optional.empty());
        when(repositoryRepository.save(any(IndexedRepository.class))).thenAnswer(inv -> {
            IndexedRepository r = inv.getArgument(0);
            if (r.getId() == null) {
                ReflectionTestUtils.setField(r, "id", repoId);
            }
            return r;
        });
        when(repositoryRepository.findByIdForUpdate(repoId)).thenReturn(Optional.of(savedRepo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(Optional.empty());
        when(jobRepository.save(any(IngestionJob.class))).thenAnswer(inv -> {
            IngestionJob j = inv.getArgument(0);
            if (j.getId() == null) {
                ReflectionTestUtils.setField(j, "id", jobId);
            }
            return j;
        });

        IngestionJobOrchestrator.EnqueueResult result =
                orchestrator.enqueueIngestion("http://www.github.com/Owner/Repo.git/", true);

        assertThat(result.jobId()).isEqualTo(jobId);
        assertThat(result.repositoryId()).isEqualTo(repoId);
        assertThat(result.slug()).isEqualTo("owner/repo");
        assertThat(result.status()).isEqualTo(IngestionJobStatus.QUEUED);
        assertThat(result.alreadyRunning()).isFalse();
        assertThat(savedRepo.getStatus()).isEqualTo(RepositoryStatus.INDEXING);

        var runnableCaptor = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(executor).execute(runnableCaptor.capture());
        verifyNoInteractions(indexingService);

        runnableCaptor.getValue().run();
        verify(indexingService).executeJob(jobId);
    }

    @Test
    void enqueueDeduplicatesWhenActiveJobAlreadyExists() {
        UUID repoId = UUID.randomUUID();
        UUID activeJobId = UUID.randomUUID();
        IndexedRepository repo = repoWithId(repoId, "owner/repo", "Owner", "Repo");
        IngestionJob activeJob = new IngestionJob(repo, false);
        ReflectionTestUtils.setField(activeJob, "id", activeJobId);
        activeJob.setStatus(IngestionJobStatus.PARSING);

        when(repositoryRepository.findBySlug("owner/repo")).thenReturn(Optional.of(repo));
        when(repositoryRepository.findByIdForUpdate(repoId)).thenReturn(Optional.of(repo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(Optional.of(activeJob));

        IngestionJobOrchestrator.EnqueueResult result =
                orchestrator.enqueueIngestion("https://github.com/owner/repo", false);

        assertThat(result.jobId()).isEqualTo(activeJobId);
        assertThat(result.repositoryId()).isEqualTo(repoId);
        assertThat(result.status()).isEqualTo(IngestionJobStatus.PARSING);
        assertThat(result.alreadyRunning()).isTrue();
        verifyNoInteractions(executor, indexingService);
        verify(jobRepository, never()).save(any());
    }

    @Test
    void enqueueRecoversFromConcurrentUniqueConstraintViolationOnSlug() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository existingRepo = repoWithId(repoId, "owner/repo", "Owner", "Repo");

        when(repositoryRepository.findBySlug("owner/repo"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(existingRepo));
        when(repositoryRepository.save(any(IndexedRepository.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate slug"))
                .thenReturn(existingRepo);
        when(repositoryRepository.findByIdForUpdate(repoId)).thenReturn(Optional.of(existingRepo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(Optional.empty());
        when(jobRepository.save(any(IngestionJob.class))).thenAnswer(inv -> {
            IngestionJob j = inv.getArgument(0);
            ReflectionTestUtils.setField(j, "id", jobId);
            return j;
        });

        IngestionJobOrchestrator.EnqueueResult result =
                orchestrator.enqueueIngestion("https://github.com/Owner/Repo", false);

        assertThat(result.jobId()).isEqualTo(jobId);
        assertThat(result.alreadyRunning()).isFalse();
        verify(executor).execute(any(Runnable.class));
    }

    @Test
    void enqueueMarksJobFailedAndRestoresRepoStatusWhenExecutorRejects() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository repo = repoWithId(repoId, "owner/repo", "Owner", "Repo");
        repo.setLatestCommitSha("abc1234");
        repo.setLastIndexedAt(Instant.now());
        IngestionJob[] savedJobHolder = new IngestionJob[1];

        when(repositoryRepository.findBySlug("owner/repo")).thenReturn(Optional.of(repo));
        when(repositoryRepository.findByIdForUpdate(repoId)).thenReturn(Optional.of(repo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(Optional.empty());
        when(jobRepository.save(any(IngestionJob.class))).thenAnswer(inv -> {
            IngestionJob j = inv.getArgument(0);
            if (j.getId() == null) {
                ReflectionTestUtils.setField(j, "id", jobId);
            }
            savedJobHolder[0] = j;
            return j;
        });
        when(jobRepository.findById(jobId)).thenAnswer(inv -> Optional.ofNullable(savedJobHolder[0]));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByFinishedAtDesc(any(), any()))
                .thenReturn(Optional.empty());
        org.mockito.Mockito.doThrow(new RejectedExecutionException("full"))
                .when(executor).execute(any(Runnable.class));

        assertThatThrownBy(() -> orchestrator.enqueueIngestion("https://github.com/Owner/Repo", false))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.TOO_MANY_REQUESTS);

        assertThat(savedJobHolder[0].getStatus()).isEqualTo(IngestionJobStatus.FAILED);
        assertThat(savedJobHolder[0].getErrorMessage()).contains("queue is currently full");
        assertThat(repo.getStatus()).isEqualTo(RepositoryStatus.READY);
    }

    @Test
    void getJobReturnsDetailsAndWarningsOrThrowsJobNotFound() {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        IndexedRepository repo = repoWithId(repoId, "owner/repo", "Owner", "Repo");
        IngestionJob job = new IngestionJob(repo, false);
        ReflectionTestUtils.setField(job, "id", jobId);
        job.setStatus(IngestionJobStatus.COMPLETED_WITH_WARNINGS);
        job.setPhase("DONE");
        job.setWarningCount(1);
        job.setFilesDiscovered(10);
        job.setFilesProcessed(8);
        job.setFilesSkipped(2);

        IngestionJobWarning warning = new IngestionJobWarning(
                job, "big.js", IngestionWarningCode.FILE_TOO_LARGE, "Exceeded max file bytes."
        );

        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        when(warningRepository.findByJobIdOrderByCreatedAtAsc(jobId)).thenReturn(List.of(warning));

        IngestionJobOrchestrator.IngestionJobDetails details = orchestrator.getJob(jobId);

        assertThat(details.jobId()).isEqualTo(jobId);
        assertThat(details.slug()).isEqualTo("owner/repo");
        assertThat(details.status()).isEqualTo(IngestionJobStatus.COMPLETED_WITH_WARNINGS);
        assertThat(details.warnings()).hasSize(1);
        assertThat(details.warnings().get(0).code()).isEqualTo(IngestionWarningCode.FILE_TOO_LARGE);

        UUID missingId = UUID.randomUUID();
        when(jobRepository.findById(missingId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> orchestrator.getJob(missingId))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.JOB_NOT_FOUND);
    }

    @Test
    void retryJobEnqueuesNonForcedJobForSameRepository() {
        UUID repoId = UUID.randomUUID();
        UUID oldJobId = UUID.randomUUID();
        UUID newJobId = UUID.randomUUID();
        IndexedRepository repo = repoWithId(repoId, "owner/repo", "Owner", "Repo");
        IngestionJob oldJob = new IngestionJob(repo, true);
        ReflectionTestUtils.setField(oldJob, "id", oldJobId);
        oldJob.setStatus(IngestionJobStatus.FAILED);

        when(jobRepository.findById(oldJobId)).thenReturn(Optional.of(oldJob));
        when(repositoryRepository.findBySlug("owner/repo")).thenReturn(Optional.of(repo));
        when(repositoryRepository.findByIdForUpdate(repoId)).thenReturn(Optional.of(repo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES)).thenReturn(Optional.empty());
        when(jobRepository.save(any(IngestionJob.class))).thenAnswer(inv -> {
            IngestionJob j = inv.getArgument(0);
            ReflectionTestUtils.setField(j, "id", newJobId);
            assertThat(j.isForceReindex()).isFalse();
            return j;
        });

        IngestionJobOrchestrator.EnqueueResult result = orchestrator.retryJob(oldJobId);

        assertThat(result.jobId()).isEqualTo(newJobId);
        assertThat(result.alreadyRunning()).isFalse();
        verify(executor).execute(any(Runnable.class));
    }

    @Test
    void enqueueRecoversFromConcurrentActiveJobUniqueConstraintViolation() {
        UUID repoId = UUID.randomUUID();
        UUID activeJobId = UUID.randomUUID();
        IndexedRepository repo = repoWithId(repoId, "owner/repo", "Owner", "Repo");
        IngestionJob activeJob = new IngestionJob(repo, false);
        ReflectionTestUtils.setField(activeJob, "id", activeJobId);
        activeJob.setStatus(IngestionJobStatus.QUEUED);

        when(repositoryRepository.findBySlug("owner/repo")).thenReturn(Optional.of(repo));
        when(repositoryRepository.findByIdForUpdate(repoId)).thenReturn(Optional.of(repo));
        when(repositoryRepository.findById(repoId)).thenReturn(Optional.of(repo));
        when(jobRepository.findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                repoId, IngestionJobStatus.ACTIVE_STATUSES))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(activeJob));
        when(jobRepository.save(any(IngestionJob.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate active job"));

        IngestionJobOrchestrator.EnqueueResult result =
                orchestrator.enqueueIngestion("https://github.com/Owner/Repo", false);

        assertThat(result.jobId()).isEqualTo(activeJobId);
        assertThat(result.repositoryId()).isEqualTo(repoId);
        assertThat(result.status()).isEqualTo(IngestionJobStatus.QUEUED);
        assertThat(result.alreadyRunning()).isTrue();
        verifyNoInteractions(executor, indexingService);
    }

    @Test
    void retryJobRejectsNonFailedJobsWithConflict() {
        UUID repoId = UUID.randomUUID();
        IndexedRepository repo = repoWithId(repoId, "owner/repo", "Owner", "Repo");

        for (IngestionJobStatus nonFailed : List.of(
                IngestionJobStatus.QUEUED,
                IngestionJobStatus.FETCHING,
                IngestionJobStatus.PARSING,
                IngestionJobStatus.INDEXING,
                IngestionJobStatus.READY,
                IngestionJobStatus.COMPLETED_WITH_WARNINGS
        )) {
            UUID jobId = UUID.randomUUID();
            IngestionJob job = new IngestionJob(repo, false);
            ReflectionTestUtils.setField(job, "id", jobId);
            job.setStatus(nonFailed);
            when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));

            assertThatThrownBy(() -> orchestrator.retryJob(jobId))
                    .isInstanceOf(ApiException.class)
                    .extracting(ex -> ((ApiException) ex).getErrorCode())
                    .isEqualTo(ErrorCode.CONFLICT);
        }
        verifyNoInteractions(executor, indexingService);
    }

    @Test
    void retryJobThrowsWhenJobDoesNotExist() {
        UUID missing = UUID.randomUUID();
        when(jobRepository.findById(missing)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> orchestrator.retryJob(missing))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.JOB_NOT_FOUND);
    }

    private static IndexedRepository repoWithId(UUID id, String slug, String owner, String name) {
        IndexedRepository repo = new IndexedRepository(
                slug, owner, name, "https://github.com/" + owner + "/" + name, "main"
        );
        ReflectionTestUtils.setField(repo, "id", id);
        return repo;
    }
}
