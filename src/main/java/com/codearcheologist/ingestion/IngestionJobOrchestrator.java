package com.codearcheologist.ingestion;

import com.codearcheologist.config.AsyncIngestionConfig;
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
import com.codearcheologist.support.RepositoryUrlNormalizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * Coordinates repository ingestion job creation, active-job deduplication, async dispatch
 * on the bounded ingestion executor, job status queries, and retries.
 */
@Service
public class IngestionJobOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(IngestionJobOrchestrator.class);
    private static final String DEFAULT_BRANCH_PLACEHOLDER = "main";

    private final IndexedRepositoryRepository repositoryRepository;
    private final IngestionJobRepository jobRepository;
    private final IngestionJobWarningRepository warningRepository;
    private final RepositoryIndexingService indexingService;
    private final Executor ingestionTaskExecutor;
    private final TransactionTemplate transactionTemplate;
    private final IngestionEventBroadcaster eventBroadcaster;

    @Autowired
    public IngestionJobOrchestrator(
            IndexedRepositoryRepository repositoryRepository,
            IngestionJobRepository jobRepository,
            IngestionJobWarningRepository warningRepository,
            RepositoryIndexingService indexingService,
            @Qualifier(AsyncIngestionConfig.INGESTION_EXECUTOR_BEAN) Executor ingestionTaskExecutor,
            PlatformTransactionManager transactionManager,
            IngestionEventBroadcaster eventBroadcaster
    ) {
        this(
                repositoryRepository,
                jobRepository,
                warningRepository,
                indexingService,
                ingestionTaskExecutor,
                new TransactionTemplate(transactionManager),
                eventBroadcaster
        );
    }

    public IngestionJobOrchestrator(
            IndexedRepositoryRepository repositoryRepository,
            IngestionJobRepository jobRepository,
            IngestionJobWarningRepository warningRepository,
            RepositoryIndexingService indexingService,
            Executor ingestionTaskExecutor,
            TransactionTemplate transactionTemplate
    ) {
        this(
                repositoryRepository,
                jobRepository,
                warningRepository,
                indexingService,
                ingestionTaskExecutor,
                transactionTemplate,
                IngestionEventBroadcaster.noop()
        );
    }

    public IngestionJobOrchestrator(
            IndexedRepositoryRepository repositoryRepository,
            IngestionJobRepository jobRepository,
            IngestionJobWarningRepository warningRepository,
            RepositoryIndexingService indexingService,
            Executor ingestionTaskExecutor,
            TransactionTemplate transactionTemplate,
            IngestionEventBroadcaster eventBroadcaster
    ) {
        this.repositoryRepository = repositoryRepository;
        this.jobRepository = jobRepository;
        this.warningRepository = warningRepository;
        this.indexingService = indexingService;
        this.ingestionTaskExecutor = ingestionTaskExecutor;
        this.transactionTemplate = transactionTemplate;
        this.eventBroadcaster = eventBroadcaster != null ? eventBroadcaster : IngestionEventBroadcaster.noop();
    }

    /**
     * Enqueues an asynchronous ingestion job for the normalized GitHub repository URL.
     * If an active job already exists for that repository, returns it with
     * {@code alreadyRunning = true} instead of scheduling a duplicate run.
     */
    public EnqueueResult enqueueIngestion(String repositoryUrl, boolean forceReindex) {
        RepositoryUrlNormalizer.NormalizedRepositoryUrl normalized =
                RepositoryUrlNormalizer.normalize(repositoryUrl);

        IndexedRepository repository = findOrCreateRepository(normalized);

        // Commit job creation strictly BEFORE dispatching to the async executor so worker
        // threads can immediately observe the QUEUED row in PostgreSQL.
        // Serialize concurrent enqueues for the same repository with a row lock and also
        // recover in a fresh transaction if a DB-level active-job unique index trips.
        EnqueueResult result = createOrReuseActiveJob(repository.getId(), forceReindex);

        if (result == null) {
            throw new ApiException(ErrorCode.INTERNAL_ERROR, "Failed to create ingestion job.");
        }

        if (result.alreadyRunning()) {
            log.info("Reusing active ingestion job {} for {}", result.jobId(), result.slug());
            return result;
        }

        UUID jobId = result.jobId();
        UUID repoId = result.repositoryId();
        try {
            ingestionTaskExecutor.execute(() -> indexingService.executeJob(jobId));
        } catch (RejectedExecutionException ex) {
            log.warn("Ingestion executor saturated; rejecting job {} for {}", jobId, result.slug());
            markRejectedJobFailed(jobId, repoId);
            throw new ApiException(
                    ErrorCode.TOO_MANY_REQUESTS,
                    "Ingestion queue is currently full. Please retry shortly."
            );
        }

        log.info("Queued ingestion job {} for {} (forceReindex={})", jobId, result.slug(), forceReindex);
        return result;
    }

    /**
     * Loads the current state and ordered warnings for an ingestion job.
     */
    public IngestionJobDetails getJob(UUID jobId) {
        return transactionTemplate.execute(status -> {
            IngestionJob job = jobRepository.findById(jobId)
                    .orElseThrow(() -> new ApiException(
                            ErrorCode.JOB_NOT_FOUND,
                            "Ingestion job not found."
                    ));
            IndexedRepository repo = job.getRepository();
            List<IngestionWarningSummary> warnings = warningRepository
                    .findByJobIdOrderByCreatedAtAsc(jobId)
                    .stream()
                    .map(IngestionJobOrchestrator::toWarningSummary)
                    .toList();

            return new IngestionJobDetails(
                    job.getId(),
                    repo.getId(),
                    repo.getSlug(),
                    job.getTargetCommitSha(),
                    job.getStatus(),
                    job.getPhase(),
                    job.isForceReindex(),
                    job.getFilesDiscovered(),
                    job.getFilesProcessed(),
                    job.getFilesSkipped(),
                    job.getFilesUnchanged(),
                    job.getChunksTotal(),
                    job.getChunksIndexed(),
                    job.getVectorsDeleted(),
                    job.getWarningCount(),
                    job.isTruncated(),
                    job.getErrorMessage(),
                    job.getStartedAt(),
                    job.getFinishedAt(),
                    job.getCreatedAt(),
                    job.getUpdatedAt(),
                    warnings
            );
        });
    }

    /**
     * Creates a new non-forced ingestion job for the repository referenced by a {@code FAILED}
     * {@code jobId}, reusing already-persisted unchanged file hashes.
     */
    public EnqueueResult retryJob(UUID jobId) {
        String canonicalUrl = transactionTemplate.execute(status -> {
            IngestionJob job = jobRepository.findById(jobId)
                    .orElseThrow(() -> new ApiException(
                            ErrorCode.JOB_NOT_FOUND,
                            "Ingestion job not found."
                    ));
            if (job.getStatus() != IngestionJobStatus.FAILED) {
                throw new ApiException(
                        ErrorCode.CONFLICT,
                        "Only failed ingestion jobs can be retried."
                );
            }
            return job.getRepository().getCanonicalUrl();
        });
        return enqueueIngestion(canonicalUrl, false);
    }

    private EnqueueResult createOrReuseActiveJob(UUID repositoryId, boolean forceReindex) {
        try {
            return transactionTemplate.execute(status -> {
                IndexedRepository managedRepo = repositoryRepository.findByIdForUpdate(repositoryId)
                        .orElseThrow(() -> new ApiException(
                                ErrorCode.REPOSITORY_NOT_FOUND,
                                "Repository could not be loaded."
                        ));

                Optional<IngestionJob> existingActive = jobRepository
                        .findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                                managedRepo.getId(),
                                IngestionJobStatus.ACTIVE_STATUSES
                        );

                if (existingActive.isPresent()) {
                    IngestionJob active = existingActive.get();
                    return new EnqueueResult(
                            active.getId(),
                            managedRepo.getId(),
                            managedRepo.getSlug(),
                            active.getStatus(),
                            true
                    );
                }

                IngestionJob job = new IngestionJob(managedRepo, forceReindex);
                job.setStatus(IngestionJobStatus.QUEUED);
                job.setPhase("WAITING");
                IngestionJob savedJob = jobRepository.save(job);

                managedRepo.setStatus(RepositoryStatus.INDEXING);
                repositoryRepository.save(managedRepo);

                return new EnqueueResult(
                        savedJob.getId(),
                        managedRepo.getId(),
                        managedRepo.getSlug(),
                        savedJob.getStatus(),
                        false
                );
            });
        } catch (DataIntegrityViolationException ex) {
            // Concurrent request inserted an active job for the same repo first; re-read in a fresh tx.
            return transactionTemplate.execute(status -> {
                IndexedRepository managedRepo = repositoryRepository.findById(repositoryId)
                        .orElseThrow(() -> ex);
                IngestionJob active = jobRepository
                        .findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                                repositoryId,
                                IngestionJobStatus.ACTIVE_STATUSES
                        )
                        .orElseThrow(() -> ex);
                return new EnqueueResult(
                        active.getId(),
                        managedRepo.getId(),
                        managedRepo.getSlug(),
                        active.getStatus(),
                        true
                );
            });
        }
    }

    private IndexedRepository findOrCreateRepository(
            RepositoryUrlNormalizer.NormalizedRepositoryUrl normalized
    ) {
        try {
            return transactionTemplate.execute(status ->
                    repositoryRepository.findBySlug(normalized.slug())
                            .orElseGet(() -> repositoryRepository.save(new IndexedRepository(
                                    normalized.slug(),
                                    normalized.owner(),
                                    normalized.name(),
                                    normalized.canonicalUrl(),
                                    DEFAULT_BRANCH_PLACEHOLDER
                            )))
            );
        } catch (DataIntegrityViolationException ex) {
            // Concurrent request created the same repository slug first; re-read in a fresh tx.
            return transactionTemplate.execute(status ->
                    repositoryRepository.findBySlug(normalized.slug())
                            .orElseThrow(() -> ex)
            );
        }
    }

    private void markRejectedJobFailed(UUID jobId, UUID repositoryId) {
        String errorMessage = "Ingestion queue is currently full. Please retry shortly.";
        transactionTemplate.executeWithoutResult(status -> {
            jobRepository.findById(jobId).ifPresent(job -> {
                job.setStatus(IngestionJobStatus.FAILED);
                job.setPhase("FAILED");
                job.setErrorMessage(errorMessage);
                job.setFinishedAt(Instant.now());
                jobRepository.save(job);
            });
            repositoryRepository.findById(repositoryId).ifPresent(repo -> {
                repo.setStatus(RepositoryIndexingService.resolveFallbackRepositoryStatus(repo, jobRepository));
                repositoryRepository.save(repo);
            });
        });
        eventBroadcaster.publishError(jobId, ErrorCode.TOO_MANY_REQUESTS.name(), errorMessage);
    }

    private static IngestionWarningSummary toWarningSummary(IngestionJobWarning warning) {
        return new IngestionWarningSummary(
                warning.getFilePath(),
                warning.getCode(),
                warning.getMessage(),
                warning.getCreatedAt()
        );
    }

    public record EnqueueResult(
            UUID jobId,
            UUID repositoryId,
            String slug,
            IngestionJobStatus status,
            boolean alreadyRunning
    ) {
    }

    public record IngestionWarningSummary(
            String filePath,
            IngestionWarningCode code,
            String message,
            Instant createdAt
    ) {
    }

    public record IngestionJobDetails(
            UUID jobId,
            UUID repositoryId,
            String slug,
            String targetCommitSha,
            IngestionJobStatus status,
            String phase,
            boolean forceReindex,
            int filesDiscovered,
            int filesProcessed,
            int filesSkipped,
            int filesUnchanged,
            int chunksTotal,
            int chunksIndexed,
            int vectorsDeleted,
            int warningCount,
            boolean isTruncated,
            String errorMessage,
            Instant startedAt,
            Instant finishedAt,
            Instant createdAt,
            Instant updatedAt,
            List<IngestionWarningSummary> warnings
    ) {
    }
}
