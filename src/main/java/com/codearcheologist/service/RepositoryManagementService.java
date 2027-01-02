package com.codearcheologist.service;

import com.codearcheologist.dto.IngestionJobSummary;
import com.codearcheologist.dto.RepositoryDetailResponse;
import com.codearcheologist.dto.RepositoryStatusResponse;
import com.codearcheologist.dto.RepositorySummary;
import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.RepositoryStatus;
import com.codearcheologist.repository.CodeChunkRecordRepository;
import com.codearcheologist.repository.IndexedRepositoryRepository;
import com.codearcheologist.repository.IngestionJobRepository;
import com.codearcheologist.support.RepositoryUrlNormalizer;
import com.codearcheologist.vector.CodeVectorIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Manages repository status lookups, listings, detail reads, and coordinated vector + database
 * deletion using PostgreSQL as the single source of truth.
 */
@Service
public class RepositoryManagementService {

    private static final Logger log = LoggerFactory.getLogger(RepositoryManagementService.class);

    private final IndexedRepositoryRepository repositoryRepository;
    private final IngestionJobRepository jobRepository;
    private final CodeChunkRecordRepository chunkRepository;
    private final CodeVectorIndex vectorIndex;
    private final TransactionTemplate transactionTemplate;
    private final TransactionTemplate readOnlyTransactionTemplate;

    @Autowired
    public RepositoryManagementService(
            IndexedRepositoryRepository repositoryRepository,
            IngestionJobRepository jobRepository,
            CodeChunkRecordRepository chunkRepository,
            CodeVectorIndex vectorIndex,
            PlatformTransactionManager transactionManager
    ) {
        this(
                repositoryRepository,
                jobRepository,
                chunkRepository,
                vectorIndex,
                new TransactionTemplate(transactionManager),
                createReadOnlyTemplate(transactionManager)
        );
    }

    public RepositoryManagementService(
            IndexedRepositoryRepository repositoryRepository,
            IngestionJobRepository jobRepository,
            CodeChunkRecordRepository chunkRepository,
            CodeVectorIndex vectorIndex,
            TransactionTemplate transactionTemplate
    ) {
        this(
                repositoryRepository,
                jobRepository,
                chunkRepository,
                vectorIndex,
                transactionTemplate,
                transactionTemplate
        );
    }

    private RepositoryManagementService(
            IndexedRepositoryRepository repositoryRepository,
            IngestionJobRepository jobRepository,
            CodeChunkRecordRepository chunkRepository,
            CodeVectorIndex vectorIndex,
            TransactionTemplate transactionTemplate,
            TransactionTemplate readOnlyTransactionTemplate
    ) {
        this.repositoryRepository = repositoryRepository;
        this.jobRepository = jobRepository;
        this.chunkRepository = chunkRepository;
        this.vectorIndex = vectorIndex;
        this.transactionTemplate = transactionTemplate;
        this.readOnlyTransactionTemplate = readOnlyTransactionTemplate;
    }

    private static TransactionTemplate createReadOnlyTemplate(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        return template;
    }

    /**
     * Returns all indexed repositories ordered by {@code last_indexed_at DESC NULLS LAST, updated_at DESC}.
     */
    public List<RepositorySummary> listRepositories() {
        return readOnlyTransactionTemplate.execute(status ->
                repositoryRepository.findAllByOrderByLastIndexedAtDesc()
                        .stream()
                        .map(RepositorySummary::from)
                        .toList()
        );
    }

    /**
     * Checks repository indexing status strictly against PostgreSQL.
     * Never invokes the embedding model or vector store.
     */
    public RepositoryStatusResponse getRepositoryStatus(String repositoryUrl) {
        RepositoryUrlNormalizer.NormalizedRepositoryUrl normalized =
                RepositoryUrlNormalizer.normalize(repositoryUrl);

        return readOnlyTransactionTemplate.execute(status -> {
            Optional<IndexedRepository> maybeRepo = repositoryRepository.findBySlug(normalized.slug());
            if (maybeRepo.isEmpty()) {
                return new RepositoryStatusResponse(normalized.canonicalUrl(), false, null, null);
            }

            IndexedRepository repo = maybeRepo.get();
            IngestionJobSummary activeJob = jobRepository
                    .findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                            repo.getId(),
                            IngestionJobStatus.ACTIVE_STATUSES
                    )
                    .map(IngestionJobSummary::from)
                    .orElse(null);

            return new RepositoryStatusResponse(
                    normalized.canonicalUrl(),
                    isIndexed(repo),
                    RepositorySummary.from(repo),
                    activeJob
            );
        });
    }

    /**
     * Returns detailed repository metadata by ID. {@code strata} is a placeholder empty map
     * until M2-03 persists stratum classifications.
     */
    public RepositoryDetailResponse getRepository(UUID id) {
        return readOnlyTransactionTemplate.execute(status -> {
            IndexedRepository repo = repositoryRepository.findById(id)
                    .orElseThrow(() -> new ApiException(
                            ErrorCode.REPOSITORY_NOT_FOUND,
                            "Repository not found."
                    ));
            return RepositoryDetailResponse.from(repo, Map.of());
        });
    }

    /**
     * Deletes a repository's vectors from {@link CodeVectorIndex} and then deletes the repository
     * row in PostgreSQL (cascading snapshots, chunks, graph data, jobs, warnings, and cache while
     * leaving linked conversations readable with {@code repository_id = NULL}).
     *
     * <p>Vector deletion runs strictly outside DB transactions so JDBC connections and row locks
     * are never held across remote calls. If vector cleanup fails, the PostgreSQL row remains
     * intact so the delete can be retried safely.</p>
     */
    public void deleteRepository(UUID id) {
        DeletionPlan plan = readOnlyTransactionTemplate.execute(status -> {
            IndexedRepository repo = repositoryRepository.findById(id)
                    .orElseThrow(() -> new ApiException(
                            ErrorCode.REPOSITORY_NOT_FOUND,
                            "Repository not found."
                    ));
            ensureNoActiveJob(id);

            Set<String> uniqueVectorIds = new LinkedHashSet<>();
            for (String vectorId : chunkRepository.findVectorIdsByRepositoryId(id)) {
                if (vectorId != null && !vectorId.isBlank()) {
                    uniqueVectorIds.add(vectorId);
                }
            }
            return new DeletionPlan(repo.getSlug(), List.copyOf(uniqueVectorIds));
        });

        if (plan == null) {
            throw new ApiException(ErrorCode.REPOSITORY_NOT_FOUND, "Repository not found.");
        }

        if (!plan.vectorIds().isEmpty()) {
            try {
                vectorIndex.deleteByIds(plan.vectorIds());
            } catch (ApiException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                log.error("Vector cleanup failed while deleting repository {} ({}); keeping DB row for retry.",
                        plan.slug(), id, ex);
                throw new ApiException(
                        ErrorCode.VECTOR_STORE_ERROR,
                        "Failed to remove repository vectors from vector store.",
                        ex
                );
            }
        }

        transactionTemplate.executeWithoutResult(status -> {
            IndexedRepository managedRepo = repositoryRepository.findByIdForUpdate(id)
                    .orElseThrow(() -> new ApiException(
                            ErrorCode.REPOSITORY_NOT_FOUND,
                            "Repository not found."
                    ));
            ensureNoActiveJob(id);
            repositoryRepository.delete(managedRepo);
        });

        log.info("Deleted repository {} ({}) and {} vector ID(s).",
                plan.slug(), id, plan.vectorIds().size());
    }

    private void ensureNoActiveJob(UUID repositoryId) {
        Optional<IngestionJob> active = jobRepository
                .findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
                        repositoryId,
                        IngestionJobStatus.ACTIVE_STATUSES
                );
        if (active.isPresent()) {
            throw new ApiException(
                    ErrorCode.CONFLICT,
                    "Cannot delete repository while an ingestion job is active."
            );
        }
    }

    private static boolean isIndexed(IndexedRepository repository) {
        RepositoryStatus status = repository.getStatus();
        if (status == RepositoryStatus.READY || status == RepositoryStatus.COMPLETED_WITH_WARNINGS) {
            return true;
        }
        return status == RepositoryStatus.INDEXING
                && repository.getLatestCommitSha() != null
                && repository.getLastIndexedAt() != null;
    }

    private record DeletionPlan(String slug, List<String> vectorIds) {
    }
}
