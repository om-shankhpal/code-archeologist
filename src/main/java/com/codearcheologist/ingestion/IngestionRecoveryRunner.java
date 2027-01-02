package com.codearcheologist.ingestion;

import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.RepositoryStatus;
import com.codearcheologist.repository.IndexedRepositoryRepository;
import com.codearcheologist.repository.IngestionJobRepository;
import com.codearcheologist.service.RepositoryIndexingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Recovers orphaned active ingestion jobs on application startup.
 *
 * <p>Because ingestion runs in-process without an external broker, any job left in
 * {@code QUEUED}, {@code FETCHING}, {@code PARSING}, or {@code INDEXING} when the JVM exits
 * is marked {@code FAILED} with an actionable restart message and its parent repository's
 * status is restored to its prior terminal state (or {@code FAILED} if never indexed).</p>
 */
@Component
public class IngestionRecoveryRunner {

    public static final String ORPHAN_ERROR_MESSAGE =
            "Interrupted by server restart. Retry to resume from unchanged file hashes.";

    private static final Logger log = LoggerFactory.getLogger(IngestionRecoveryRunner.class);

    private final IngestionJobRepository jobRepository;
    private final IndexedRepositoryRepository repositoryRepository;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public IngestionRecoveryRunner(
            ObjectProvider<IngestionJobRepository> jobRepositoryProvider,
            ObjectProvider<IndexedRepositoryRepository> repositoryRepositoryProvider,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider
    ) {
        this.jobRepository = jobRepositoryProvider.getIfAvailable();
        this.repositoryRepository = repositoryRepositoryProvider.getIfAvailable();
        PlatformTransactionManager txManager = transactionManagerProvider.getIfAvailable();
        this.transactionTemplate = txManager != null ? new TransactionTemplate(txManager) : null;
    }

    public IngestionRecoveryRunner(
            IngestionJobRepository jobRepository,
            IndexedRepositoryRepository repositoryRepository,
            PlatformTransactionManager transactionManager
    ) {
        this(jobRepository, repositoryRepository, new TransactionTemplate(transactionManager));
    }

    public IngestionRecoveryRunner(
            IngestionJobRepository jobRepository,
            IndexedRepositoryRepository repositoryRepository,
            TransactionTemplate transactionTemplate
    ) {
        this.jobRepository = jobRepository;
        this.repositoryRepository = repositoryRepository;
        this.transactionTemplate = transactionTemplate;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        int recovered = recoverOrphanedJobs();
        if (recovered > 0) {
            log.warn("Recovered {} orphaned ingestion job(s) after server restart.", recovered);
        }
    }

    /**
     * Transitions all active ingestion jobs to {@code FAILED} and restores parent repository
     * statuses. Safe and idempotent when no orphaned jobs exist.
     *
     * @return number of orphaned jobs transitioned to {@code FAILED}
     */
    public int recoverOrphanedJobs() {
        if (jobRepository == null || repositoryRepository == null || transactionTemplate == null) {
            log.debug("Skipping orphaned ingestion job recovery because JPA persistence is unavailable.");
            return 0;
        }
        Integer count = transactionTemplate.execute(status -> {
            List<IngestionJob> orphanedJobs =
                    jobRepository.findByStatusIn(IngestionJobStatus.ACTIVE_STATUSES);

            if (orphanedJobs.isEmpty()) {
                return 0;
            }

            Instant now = Instant.now();
            Set<UUID> touchedRepoIds = new HashSet<>();

            for (IngestionJob job : orphanedJobs) {
                job.setStatus(IngestionJobStatus.FAILED);
                job.setPhase("INTERRUPTED");
                job.setErrorMessage(ORPHAN_ERROR_MESSAGE);
                job.setFinishedAt(now);
                jobRepository.save(job);

                IndexedRepository repo = job.getRepository();
                if (touchedRepoIds.add(repo.getId())) {
                    RepositoryStatus restored =
                            RepositoryIndexingService.resolveFallbackRepositoryStatus(repo, jobRepository);
                    repo.setStatus(restored);
                    repositoryRepository.save(repo);
                }
            }

            return orphanedJobs.size();
        });
        return count != null ? count : 0;
    }
}
