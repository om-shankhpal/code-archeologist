package com.codearcheologist.service;

import com.codearcheologist.dto.RepositorySummary;
import com.codearcheologist.exception.ApiException;
import com.codearcheologist.ingestion.AdaptiveBackoffRunner;
import com.codearcheologist.ingestion.ExtractedFile;
import com.codearcheologist.ingestion.ExtractionResult;
import com.codearcheologist.ingestion.ExtractionWarning;
import com.codearcheologist.ingestion.IngestionEventBroadcaster;
import com.codearcheologist.model.CodeChunkRecord;
import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.IngestionJobWarning;
import com.codearcheologist.model.IngestionWarningCode;
import com.codearcheologist.model.RepositoryFileSnapshot;
import com.codearcheologist.model.RepositoryStatus;
import com.codearcheologist.repository.CodeChunkRecordRepository;
import com.codearcheologist.repository.IndexedRepositoryRepository;
import com.codearcheologist.repository.IngestionJobRepository;
import com.codearcheologist.repository.IngestionJobWarningRepository;
import com.codearcheologist.repository.RepositoryFileSnapshotRepository;
import com.codearcheologist.vector.CodeVectorIndex;
import com.codearcheologist.vector.VectorChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Executes the asynchronous {@link IngestionJob} state machine:
 * {@code QUEUED -> FETCHING -> PARSING -> INDEXING -> READY | COMPLETED_WITH_WARNINGS | FAILED}.
 *
 * <p>Performs commit-SHA fast-path short-circuiting, SHA-256 content-hash diffing against
 * PostgreSQL {@code repository_files}, line-aware chunking (upgraded to symbol-aware in M2-03),
 * batched {@link CodeVectorIndex} upserts with {@link AdaptiveBackoffRunner}, transactional
 * snapshot/chunk persistence, and stale {@code vector_id} deletion strictly <em>after</em> new
 * vectors are upserted and persisted.</p>
 */
@Service
public class RepositoryIndexingService {

    public static final String PLACEHOLDER_STRATUM = "UNCLASSIFIED";
    private static final int DEFAULT_EMBED_BATCH_SIZE = 32;
    private static final int MAX_ERROR_MESSAGE_LENGTH = 500;
    private static final Pattern SECRET_PATTERN = Pattern.compile(
            "(?i)(?<prefix>authorization\\s*:\\s*bearer\\s+|bearer\\s+)[A-Za-z0-9._~+/=-]+|"
                    + "(?i)(?<kv>(?:authorization|api[_-]?key|access[_-]?token|refresh[_-]?token|token|secret|password|key)\\s*[:=]\\s*)[^\\s,;\"'&]+|"
                    + "\\b(?:ghp|gho|ghu|ghs|ghr|AIza|pcsk)_[A-Za-z0-9_-]{8,}\\b|"
                    + "\\bgithub_pat_[A-Za-z0-9_]{12,}\\b"
    );
    private static final List<IngestionJobStatus> COMPLETED_STATUSES = List.of(
            IngestionJobStatus.READY,
            IngestionJobStatus.COMPLETED_WITH_WARNINGS
    );

    private static final Logger log = LoggerFactory.getLogger(RepositoryIndexingService.class);

    private final GitHubRepositoryService gitHubRepositoryService;
    private final GitHubContentService gitHubContentService;
    private final CodeChunkingService chunkingService;
    private final CodeVectorIndex vectorIndex;
    private final AdaptiveBackoffRunner backoffRunner;
    private final IndexedRepositoryRepository repositoryRepository;
    private final IngestionJobRepository jobRepository;
    private final IngestionJobWarningRepository warningRepository;
    private final RepositoryFileSnapshotRepository fileSnapshotRepository;
    private final CodeChunkRecordRepository chunkRepository;
    private final TransactionTemplate transactionTemplate;
    private final int embedBatchSize;
    private final IngestionEventBroadcaster eventBroadcaster;

    @Autowired
    public RepositoryIndexingService(
            GitHubRepositoryService gitHubRepositoryService,
            GitHubContentService gitHubContentService,
            CodeChunkingService chunkingService,
            CodeVectorIndex vectorIndex,
            AdaptiveBackoffRunner backoffRunner,
            IndexedRepositoryRepository repositoryRepository,
            IngestionJobRepository jobRepository,
            IngestionJobWarningRepository warningRepository,
            RepositoryFileSnapshotRepository fileSnapshotRepository,
            CodeChunkRecordRepository chunkRepository,
            PlatformTransactionManager transactionManager,
            IngestionEventBroadcaster eventBroadcaster,
            @Value("${ingestion.embed-batch-size:" + DEFAULT_EMBED_BATCH_SIZE + "}") int embedBatchSize
    ) {
        this(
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
                new TransactionTemplate(transactionManager),
                embedBatchSize,
                eventBroadcaster
        );
    }

    public RepositoryIndexingService(
            GitHubRepositoryService gitHubRepositoryService,
            GitHubContentService gitHubContentService,
            CodeChunkingService chunkingService,
            CodeVectorIndex vectorIndex,
            AdaptiveBackoffRunner backoffRunner,
            IndexedRepositoryRepository repositoryRepository,
            IngestionJobRepository jobRepository,
            IngestionJobWarningRepository warningRepository,
            RepositoryFileSnapshotRepository fileSnapshotRepository,
            CodeChunkRecordRepository chunkRepository,
            TransactionTemplate transactionTemplate,
            int embedBatchSize
    ) {
        this(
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
                transactionTemplate,
                embedBatchSize,
                IngestionEventBroadcaster.noop()
        );
    }

    public RepositoryIndexingService(
            GitHubRepositoryService gitHubRepositoryService,
            GitHubContentService gitHubContentService,
            CodeChunkingService chunkingService,
            CodeVectorIndex vectorIndex,
            AdaptiveBackoffRunner backoffRunner,
            IndexedRepositoryRepository repositoryRepository,
            IngestionJobRepository jobRepository,
            IngestionJobWarningRepository warningRepository,
            RepositoryFileSnapshotRepository fileSnapshotRepository,
            CodeChunkRecordRepository chunkRepository,
            TransactionTemplate transactionTemplate,
            int embedBatchSize,
            IngestionEventBroadcaster eventBroadcaster
    ) {
        if (embedBatchSize <= 0) {
            throw new IllegalArgumentException("ingestion.embed-batch-size must be > 0.");
        }
        this.gitHubRepositoryService = gitHubRepositoryService;
        this.gitHubContentService = gitHubContentService;
        this.chunkingService = chunkingService;
        this.vectorIndex = vectorIndex;
        this.backoffRunner = backoffRunner;
        this.repositoryRepository = repositoryRepository;
        this.jobRepository = jobRepository;
        this.warningRepository = warningRepository;
        this.fileSnapshotRepository = fileSnapshotRepository;
        this.chunkRepository = chunkRepository;
        this.transactionTemplate = transactionTemplate;
        this.embedBatchSize = embedBatchSize;
        this.eventBroadcaster = eventBroadcaster != null ? eventBroadcaster : IngestionEventBroadcaster.noop();
    }

    /**
     * Runs the full ingestion pipeline for an already-persisted {@code QUEUED} job.
     *
     * <p>All network calls to GitHub and Pinecone run strictly outside database transactions
     * so JDBC connections are never held idle during remote I/O or retry backoff.</p>
     */
    public void executeJob(UUID jobId) {
        JobContext context = loadAndStartJob(jobId);
        if (context == null) {
            log.warn("Skipping ingestion execution because job {} was not found.", jobId);
            return;
        }

        boolean persistedNewState = false;
        int warningCount = 0;

        try {
            // Stage 1: Resolve lightweight repository metadata (default branch + HEAD SHA)
            GitHubRepositoryService.GitHubRepoMetadata metadata =
                    gitHubRepositoryService.getRepositoryMetadata(context.canonicalUrl());
            String commitSha = metadata.latestCommitSha();
            String defaultBranch = metadata.defaultBranch();

            updateJobMetadata(jobId, context.repositoryId(), defaultBranch, commitSha);

            // Fast-path SHA short-circuit when commit is unchanged and forceReindex is false
            if (shouldShortCircuit(context, commitSha)) {
                completeShortCircuit(jobId, context);
                log.info(
                        "Ingestion job {} short-circuited for {} at unchanged commit {}",
                        jobId, context.slug(), commitSha
                );
                return;
            }

            // Stage 2: Stream archive to temp file, extract, filter, and cap files
            updateJobPhase(jobId, IngestionJobStatus.FETCHING, "DOWNLOADING");
            ExtractionResult extraction = gitHubContentService.fetchAndExtract(
                    context.owner(), context.name(), commitSha
            );

            warningCount += persistExtractionWarnings(jobId, extraction.warnings());
            int filesDiscovered = extraction.files().size() + extraction.filesSkipped();
            recordExtractionStats(jobId, filesDiscovered, extraction.filesSkipped(), extraction.truncated(), warningCount);

            if (extraction.files().isEmpty()) {
                failJob(jobId, context.repositoryId(), false,
                        "No supported source files found in the repository.");
                return;
            }

            // Stage 3: Diff extracted files against stored repository_files snapshots
            updateJobPhase(jobId, IngestionJobStatus.PARSING, "DIFFING");
            FileDiff diff = computeDiff(context.repositoryId(), extraction.files(), context.forceReindex());

            // Stage 4: Line-aware chunking for added and modified files
            updateJobPhase(jobId, IngestionJobStatus.PARSING, "CHUNKING");
            List<PreparedFile> preparedFiles = new ArrayList<>(diff.changedFiles().size());
            List<VectorChunk> vectorChunks = new ArrayList<>();
            Set<String> newVectorIds = new HashSet<>();

            for (FileChange change : diff.changedFiles()) {
                ExtractedFile extracted = change.extractedFile();
                String language = CodeChunkingService.detectLanguage(extracted.path());
                List<CodeChunkingService.CodeChunkDatum> chunks =
                        chunkingService.chunkFile(extracted, context.slug(), jobId, language);

                preparedFiles.add(new PreparedFile(change, language, chunks));

                for (CodeChunkingService.CodeChunkDatum chunk : chunks) {
                    newVectorIds.add(chunk.vectorId());
                    vectorChunks.add(new VectorChunk(
                            chunk.vectorId(),
                            chunk.content(),
                            context.slug(),
                            extracted.path(),
                            chunk.chunkIndex(),
                            chunk.language(),
                            chunk.symbolName(),
                            chunk.symbolKind() != null ? chunk.symbolKind().name() : null,
                            chunk.startLine(),
                            chunk.endLine(),
                            chunk.isTest(),
                            Map.of("commitSha", commitSha)
                    ));
                }
            }

            recordChunkingStats(jobId, diff.unchangedFileIds().size(), diff.changedFiles().size(), vectorChunks.size());

            // Stage 5: Upsert new vectors in bounded batches with adaptive backoff
            updateJobPhase(jobId, IngestionJobStatus.INDEXING, "EMBEDDING");
            int indexedChunks = 0;
            for (int i = 0; i < vectorChunks.size(); i += embedBatchSize) {
                int end = Math.min(i + embedBatchSize, vectorChunks.size());
                List<VectorChunk> batch = List.copyOf(vectorChunks.subList(i, end));
                int batchStart = i + 1;

                warningCount += upsertBatchWithBackoff(jobId, batch, batchStart, end, vectorChunks.size());

                indexedChunks += batch.size();
                updateIndexedProgress(jobId, indexedChunks, warningCount);
            }

            // Stage 6: Persist snapshots & code_chunks atomically in Postgres BEFORE deleting stale vectors
            updateJobPhase(jobId, IngestionJobStatus.INDEXING, "PERSISTING");
            int finalWarningCountForDb = warningCount;
            persistDiffAndUpdateRepository(
                    jobId,
                    context.repositoryId(),
                    commitSha,
                    defaultBranch,
                    extraction.truncated(),
                    diff,
                    preparedFiles,
                    finalWarningCountForDb
            );
            persistedNewState = true;

            // Stage 7: Delete stale vector IDs strictly AFTER new vectors are upserted and persisted
            List<String> staleIdsToDelete = diff.staleVectorIds().stream()
                    .filter(id -> id != null && !id.isBlank() && !newVectorIds.contains(id))
                    .toList();

            int vectorsDeleted = 0;
            if (!staleIdsToDelete.isEmpty()) {
                updateJobPhase(jobId, IngestionJobStatus.INDEXING, "CLEANING_STALE");
                warningCount += deleteStaleVectorsWithBackoff(jobId, staleIdsToDelete);
                vectorsDeleted = staleIdsToDelete.size();
            }

            // Stage 8: Finalize job status
            finalizeSuccess(jobId, context.repositoryId(), vectorsDeleted, warningCount);

            log.info(
                    "Ingestion job {} finished for {} (commit={}, unchanged={}, processed={}, deletedFiles={}, chunks={}, staleVectorsDeleted={}, warnings={})",
                    jobId, context.slug(), commitSha, diff.unchangedFileIds().size(),
                    diff.changedFiles().size(), diff.deletedFileIds().size(),
                    vectorChunks.size(), vectorsDeleted, warningCount
            );
        } catch (RuntimeException ex) {
            String safeMessage = sanitizeErrorMessage(persistedNewState
                    ? "Stale vector cleanup failed after indexing: " + toSafeErrorMessage(ex)
                    : toSafeErrorMessage(ex));
            log.error("Ingestion job {} failed for {} (persistedNewState={}): {}",
                    jobId, context.slug(), persistedNewState, safeMessage, ex);
            failJob(jobId, context.repositoryId(), persistedNewState, safeMessage);
        }
    }

    /**
     * Resolves the repository status to restore when an active job fails or is recovered after
     * a JVM restart. Restores the last completed job's status ({@code READY} or
     * {@code COMPLETED_WITH_WARNINGS}) if the repository was previously indexed, or {@code FAILED}
     * if it has never completed indexing.
     */
    public static RepositoryStatus resolveFallbackRepositoryStatus(
            IndexedRepository repository,
            IngestionJobRepository jobRepository
    ) {
        if (repository.getLatestCommitSha() == null || repository.getLastIndexedAt() == null) {
            return RepositoryStatus.FAILED;
        }
        Optional<IngestionJob> lastCompleted = jobRepository
                .findFirstByRepositoryIdAndStatusInOrderByFinishedAtDesc(
                        repository.getId(),
                        COMPLETED_STATUSES
                );
        if (lastCompleted.isPresent()
                && lastCompleted.get().getStatus() == IngestionJobStatus.COMPLETED_WITH_WARNINGS) {
            return RepositoryStatus.COMPLETED_WITH_WARNINGS;
        }
        return RepositoryStatus.READY;
    }

    private JobContext loadAndStartJob(UUID jobId) {
        JobStartResult start = transactionTemplate.execute(status -> {
            Optional<IngestionJob> maybeJob = jobRepository.findById(jobId);
            if (maybeJob.isEmpty()) {
                return null;
            }
            IngestionJob job = maybeJob.get();
            IndexedRepository repo = job.getRepository();

            Optional<IngestionJob> lastFinished = jobRepository
                    .findFirstByRepositoryIdAndStatusNotInOrderByFinishedAtDesc(
                            repo.getId(),
                            IngestionJobStatus.ACTIVE_STATUSES
                    );

            job.setStatus(IngestionJobStatus.FETCHING);
            job.setPhase("FETCHING_METADATA");
            job.setStartedAt(Instant.now());
            jobRepository.save(job);

            JobContext context = new JobContext(
                    job.getId(),
                    repo.getId(),
                    repo.getSlug(),
                    repo.getOwner(),
                    repo.getName(),
                    repo.getCanonicalUrl(),
                    repo.getDefaultBranch(),
                    repo.getLatestCommitSha(),
                    repo.getLastIndexedAt(),
                    repo.getTotalFiles(),
                    repo.getTotalChunks(),
                    repo.isTruncated(),
                    lastFinished.map(IngestionJob::getStatus).orElse(null),
                    lastFinished.map(IngestionJob::getTargetCommitSha).orElse(null),
                    job.isForceReindex()
            );
            return new JobStartResult(context, IngestionEventBroadcaster.JobSnapshotPayload.from(job));
        });
        if (start == null) {
            return null;
        }
        eventBroadcaster.publishProgress(start.snapshot(), true);
        return start.context();
    }

    private boolean shouldShortCircuit(JobContext context, String latestCommitSha) {
        if (context.forceReindex()) {
            return false;
        }
        if (context.previousCommitSha() == null || context.previousLastIndexedAt() == null) {
            return false;
        }
        if (context.lastFinishedStatus() == IngestionJobStatus.FAILED
                && latestCommitSha.equals(context.lastFinishedCommitSha())) {
            return false;
        }
        return context.previousCommitSha().equals(latestCommitSha);
    }

    private void updateJobMetadata(UUID jobId, UUID repositoryId, String defaultBranch, String commitSha) {
        transactionTemplate.executeWithoutResult(status -> {
            jobRepository.findById(jobId).ifPresent(job -> {
                job.setTargetCommitSha(commitSha);
                jobRepository.save(job);
            });
            repositoryRepository.findById(repositoryId).ifPresent(repo -> {
                if (!defaultBranch.equals(repo.getDefaultBranch())) {
                    repo.setDefaultBranch(defaultBranch);
                    repositoryRepository.save(repo);
                }
            });
        });
    }

    private void completeShortCircuit(UUID jobId, JobContext context) {
        CompletionEvent event = transactionTemplate.execute(status -> {
            IndexedRepository repo = repositoryRepository.findById(context.repositoryId()).orElse(null);
            IngestionJob job = jobRepository.findById(jobId).orElse(null);
            if (job == null || repo == null) {
                return null;
            }
            RepositoryStatus restoredRepoStatus = resolveFallbackRepositoryStatus(repo, jobRepository);
            repo.setStatus(restoredRepoStatus == RepositoryStatus.FAILED
                    ? RepositoryStatus.READY
                    : restoredRepoStatus);
            repositoryRepository.save(repo);

            job.setStatus(IngestionJobStatus.READY);
            job.setPhase("DONE");
            job.setFilesDiscovered(context.previousTotalFiles());
            job.setFilesUnchanged(context.previousTotalFiles());
            job.setFilesProcessed(0);
            job.setFilesSkipped(0);
            job.setChunksTotal(context.previousTotalChunks());
            job.setChunksIndexed(0);
            job.setVectorsDeleted(0);
            job.setTruncated(context.previousTruncated());
            job.setErrorMessage(null);
            job.setFinishedAt(Instant.now());
            jobRepository.save(job);

            return new CompletionEvent(
                    IngestionEventBroadcaster.JobSnapshotPayload.from(job),
                    RepositorySummary.from(repo)
            );
        });
        if (event != null) {
            eventBroadcaster.publishDone(event.snapshot(), event.repositorySummary());
        }
    }

    private void updateJobPhase(UUID jobId, IngestionJobStatus jobStatus, String phase) {
        IngestionEventBroadcaster.JobSnapshotPayload snapshot = transactionTemplate.execute(status ->
                jobRepository.findById(jobId).map(job -> {
                    job.setStatus(jobStatus);
                    job.setPhase(phase);
                    jobRepository.save(job);
                    return IngestionEventBroadcaster.JobSnapshotPayload.from(job);
                }).orElse(null)
        );
        if (snapshot != null) {
            eventBroadcaster.publishProgress(snapshot, true);
        }
    }

    private int persistExtractionWarnings(UUID jobId, List<ExtractionWarning> warnings) {
        if (warnings == null || warnings.isEmpty()) {
            return 0;
        }
        Boolean persisted = transactionTemplate.execute(status -> {
            IngestionJob job = jobRepository.findById(jobId).orElse(null);
            if (job == null) {
                return false;
            }
            List<IngestionJobWarning> rows = new ArrayList<>(warnings.size());
            for (ExtractionWarning warning : warnings) {
                rows.add(new IngestionJobWarning(job, warning.filePath(), warning.code(), warning.message()));
            }
            warningRepository.saveAll(rows);
            return true;
        });
        if (Boolean.TRUE.equals(persisted)) {
            for (ExtractionWarning warning : warnings) {
                eventBroadcaster.publishWarning(jobId, warning.filePath(), warning.code(), warning.message());
            }
        }
        return warnings.size();
    }

    private void recordExtractionStats(
            UUID jobId,
            int filesDiscovered,
            int filesSkipped,
            boolean truncated,
            int warningCount
    ) {
        IngestionEventBroadcaster.JobSnapshotPayload snapshot = transactionTemplate.execute(status ->
                jobRepository.findById(jobId).map(job -> {
                    job.setFilesDiscovered(filesDiscovered);
                    job.setFilesSkipped(filesSkipped);
                    job.setTruncated(truncated);
                    job.setWarningCount(warningCount);
                    jobRepository.save(job);
                    return IngestionEventBroadcaster.JobSnapshotPayload.from(job);
                }).orElse(null)
        );
        if (snapshot != null) {
            eventBroadcaster.publishProgress(snapshot, false);
        }
    }

    private FileDiff computeDiff(UUID repositoryId, List<ExtractedFile> extractedFiles, boolean forceReindex) {
        return transactionTemplate.execute(status -> {
            List<RepositoryFileSnapshot> existingSnapshots =
                    fileSnapshotRepository.findByRepositoryIdOrderByPathAsc(repositoryId);

            Map<String, RepositoryFileSnapshot> existingByPath = new HashMap<>(existingSnapshots.size());
            for (RepositoryFileSnapshot snapshot : existingSnapshots) {
                existingByPath.put(snapshot.getPath(), snapshot);
            }

            List<FileChange> changedFiles = new ArrayList<>();
            List<UUID> unchangedFileIds = new ArrayList<>();
            Set<String> seenPaths = new HashSet<>(extractedFiles.size());
            List<UUID> filesLosingOldChunks = new ArrayList<>();
            List<UUID> deletedFileIds = new ArrayList<>();

            for (ExtractedFile extracted : extractedFiles) {
                seenPaths.add(extracted.path());
                RepositoryFileSnapshot existing = existingByPath.get(extracted.path());

                if (existing == null) {
                    changedFiles.add(new FileChange(extracted, null));
                } else if (!forceReindex && existing.getContentHash().equals(extracted.contentHash())) {
                    unchangedFileIds.add(existing.getId());
                } else {
                    changedFiles.add(new FileChange(extracted, existing.getId()));
                    filesLosingOldChunks.add(existing.getId());
                }
            }

            for (RepositoryFileSnapshot snapshot : existingSnapshots) {
                if (!seenPaths.contains(snapshot.getPath())) {
                    deletedFileIds.add(snapshot.getId());
                    filesLosingOldChunks.add(snapshot.getId());
                }
            }

            Set<String> staleVectorIds = new LinkedHashSet<>();
            if (!filesLosingOldChunks.isEmpty()) {
                List<CodeChunkRecord> oldChunks = chunkRepository.findByFileIdIn(filesLosingOldChunks);
                for (CodeChunkRecord oldChunk : oldChunks) {
                    if (oldChunk.getVectorId() != null && !oldChunk.getVectorId().isBlank()) {
                        staleVectorIds.add(oldChunk.getVectorId());
                    }
                }
            }

            return new FileDiff(
                    changedFiles,
                    unchangedFileIds,
                    deletedFileIds,
                    List.copyOf(staleVectorIds)
            );
        });
    }

    private void recordChunkingStats(UUID jobId, int unchangedCount, int processedCount, int chunksTotal) {
        IngestionEventBroadcaster.JobSnapshotPayload snapshot = transactionTemplate.execute(status ->
                jobRepository.findById(jobId).map(job -> {
                    job.setFilesUnchanged(unchangedCount);
                    job.setFilesProcessed(processedCount);
                    job.setChunksTotal(chunksTotal);
                    jobRepository.save(job);
                    return IngestionEventBroadcaster.JobSnapshotPayload.from(job);
                }).orElse(null)
        );
        if (snapshot != null) {
            eventBroadcaster.publishProgress(snapshot, true);
        }
    }

    private int upsertBatchWithBackoff(
            UUID jobId,
            List<VectorChunk> batch,
            int batchStart,
            int batchEnd,
            int totalChunks
    ) {
        int[] retryWarnings = {0};
        String operation = "vector upsert batch " + batchStart + "-" + batchEnd + "/" + totalChunks;
        backoffRunner.run(
                operation,
                () -> vectorIndex.upsert(batch),
                (attempt, delayMs, error) -> {
                    retryWarnings[0]++;
                    persistRetryWarning(
                            jobId,
                            "Retrying " + operation + " (attempt " + attempt + ") after " + delayMs + " ms."
                    );
                }
        );
        return retryWarnings[0];
    }

    private int deleteStaleVectorsWithBackoff(UUID jobId, List<String> staleVectorIds) {
        int[] retryWarnings = {0};
        String operation = "stale vector delete (" + staleVectorIds.size() + " ids)";
        backoffRunner.run(
                operation,
                () -> vectorIndex.deleteByIds(staleVectorIds),
                (attempt, delayMs, error) -> {
                    retryWarnings[0]++;
                    persistRetryWarning(
                            jobId,
                            "Retrying " + operation + " (attempt " + attempt + ") after " + delayMs + " ms."
                    );
                }
        );
        return retryWarnings[0];
    }

    private void persistRetryWarning(UUID jobId, String message) {
        Boolean persisted = transactionTemplate.execute(status ->
                jobRepository.findById(jobId).map(job -> {
                    warningRepository.save(new IngestionJobWarning(
                            job,
                            null,
                            IngestionWarningCode.EMBED_RETRY,
                            message
                    ));
                    job.setWarningCount(job.getWarningCount() + 1);
                    jobRepository.save(job);
                    return true;
                }).orElse(false)
        );
        if (Boolean.TRUE.equals(persisted)) {
            eventBroadcaster.publishWarning(jobId, null, IngestionWarningCode.EMBED_RETRY, message);
        }
    }

    private void updateIndexedProgress(UUID jobId, int indexedChunks, int warningCount) {
        IngestionEventBroadcaster.JobSnapshotPayload snapshot = transactionTemplate.execute(status ->
                jobRepository.findById(jobId).map(job -> {
                    job.setChunksIndexed(indexedChunks);
                    job.setWarningCount(warningCount);
                    jobRepository.save(job);
                    return IngestionEventBroadcaster.JobSnapshotPayload.from(job);
                }).orElse(null)
        );
        if (snapshot != null) {
            eventBroadcaster.publishProgress(snapshot, false);
        }
    }

    private void persistDiffAndUpdateRepository(
            UUID jobId,
            UUID repositoryId,
            String commitSha,
            String defaultBranch,
            boolean truncated,
            FileDiff diff,
            List<PreparedFile> preparedFiles,
            int warningCount
    ) {
        transactionTemplate.executeWithoutResult(status -> {
            IndexedRepository repo = repositoryRepository.findById(repositoryId)
                    .orElseThrow(() -> new IllegalStateException("Indexed repository disappeared: " + repositoryId));

            List<UUID> modifiedFileIds = new ArrayList<>();
            Map<String, RepositoryFileSnapshot> existingModifiedMap = new LinkedHashMap<>();

            for (PreparedFile prepared : preparedFiles) {
                UUID existingId = prepared.change().existingFileId();
                if (existingId != null) {
                    modifiedFileIds.add(existingId);
                }
            }

            boolean deletedAnyChunks = false;
            if (!modifiedFileIds.isEmpty()) {
                for (RepositoryFileSnapshot snapshot : fileSnapshotRepository.findAllById(modifiedFileIds)) {
                    existingModifiedMap.put(snapshot.getPath(), snapshot);
                }
                chunkRepository.deleteByFileIdIn(modifiedFileIds);
                deletedAnyChunks = true;
            }

            if (!diff.deletedFileIds().isEmpty()) {
                chunkRepository.deleteByFileIdIn(diff.deletedFileIds());
                deletedAnyChunks = true;
            }

            // Flush chunk deletions before snapshot deletes or chunk inserts so Hibernate's
            // default INSERT-before-DELETE action queue never violates unique/FK constraints.
            if (deletedAnyChunks) {
                chunkRepository.flush();
            }

            if (!diff.deletedFileIds().isEmpty()) {
                fileSnapshotRepository.deleteAllById(diff.deletedFileIds());
                fileSnapshotRepository.flush();
            }

            // Refresh commit_sha on unchanged snapshots so snapshot metadata stays aligned with HEAD.
            if (!diff.unchangedFileIds().isEmpty()) {
                List<RepositoryFileSnapshot> unchangedSnapshots =
                        fileSnapshotRepository.findAllById(diff.unchangedFileIds());
                for (RepositoryFileSnapshot snapshot : unchangedSnapshots) {
                    snapshot.setCommitSha(commitSha);
                }
                fileSnapshotRepository.saveAll(unchangedSnapshots);
            }

            List<CodeChunkRecord> newChunkRecords = new ArrayList<>();
            for (PreparedFile prepared : preparedFiles) {
                ExtractedFile extracted = prepared.change().extractedFile();
                RepositoryFileSnapshot snapshot = existingModifiedMap.get(extracted.path());

                if (snapshot == null) {
                    snapshot = new RepositoryFileSnapshot(
                            repo,
                            extracted.path(),
                            prepared.language(),
                            PLACEHOLDER_STRATUM,
                            extracted.contentHash(),
                            extracted.lineCount(),
                            extracted.sizeBytes(),
                            extracted.isTest(),
                            extracted.content(),
                            commitSha
                    );
                } else {
                    snapshot.setLanguage(prepared.language());
                    snapshot.setContentHash(extracted.contentHash());
                    snapshot.setLineCount(extracted.lineCount());
                    snapshot.setSizeBytes(extracted.sizeBytes());
                    snapshot.setTest(extracted.isTest());
                    snapshot.setContent(extracted.content());
                    snapshot.setCommitSha(commitSha);
                }

                RepositoryFileSnapshot savedSnapshot = fileSnapshotRepository.save(snapshot);

                for (CodeChunkingService.CodeChunkDatum chunk : prepared.chunks()) {
                    newChunkRecords.add(new CodeChunkRecord(
                            repo,
                            savedSnapshot,
                            chunk.vectorId(),
                            chunk.chunkIndex(),
                            chunk.symbolName(),
                            chunk.symbolKind(),
                            chunk.language(),
                            chunk.startLine(),
                            chunk.endLine(),
                            chunk.contentHash(),
                            chunk.isTest(),
                            chunk.tokenEstimate(),
                            chunk.content()
                    ));
                }
            }

            if (!newChunkRecords.isEmpty()) {
                chunkRepository.saveAll(newChunkRecords);
            }

            int totalFiles = (int) fileSnapshotRepository.countByRepositoryId(repositoryId);
            int totalChunks = (int) chunkRepository.countByRepositoryId(repositoryId);

            repo.setDefaultBranch(defaultBranch);
            repo.setLatestCommitSha(commitSha);
            repo.setTotalFiles(totalFiles);
            repo.setTotalChunks(totalChunks);
            repo.setTruncated(truncated);
            repo.setLastIndexedAt(Instant.now());
            repo.setStatus(warningCount > 0
                    ? RepositoryStatus.COMPLETED_WITH_WARNINGS
                    : RepositoryStatus.READY);
            repositoryRepository.save(repo);

            jobRepository.findById(jobId).ifPresent(job -> {
                job.setWarningCount(warningCount);
                jobRepository.save(job);
            });
        });
    }

    private void finalizeSuccess(UUID jobId, UUID repositoryId, int vectorsDeleted, int warningCount) {
        CompletionEvent event = transactionTemplate.execute(status -> {
            IngestionJobStatus finalJobStatus = warningCount > 0
                    ? IngestionJobStatus.COMPLETED_WITH_WARNINGS
                    : IngestionJobStatus.READY;
            RepositoryStatus finalRepoStatus = warningCount > 0
                    ? RepositoryStatus.COMPLETED_WITH_WARNINGS
                    : RepositoryStatus.READY;

            IngestionEventBroadcaster.JobSnapshotPayload snapshot = jobRepository.findById(jobId).map(job -> {
                job.setVectorsDeleted(vectorsDeleted);
                job.setWarningCount(warningCount);
                job.setStatus(finalJobStatus);
                job.setPhase("DONE");
                job.setErrorMessage(null);
                job.setFinishedAt(Instant.now());
                jobRepository.save(job);
                return IngestionEventBroadcaster.JobSnapshotPayload.from(job);
            }).orElse(null);

            RepositorySummary summary = repositoryRepository.findById(repositoryId).map(repo -> {
                repo.setStatus(finalRepoStatus);
                repositoryRepository.save(repo);
                return RepositorySummary.from(repo);
            }).orElse(null);

            return snapshot != null ? new CompletionEvent(snapshot, summary) : null;
        });
        if (event != null) {
            eventBroadcaster.publishDone(event.snapshot(), event.repositorySummary());
        }
    }

    private void failJob(UUID jobId, UUID repositoryId, boolean persistedNewState, String errorMessage) {
        transactionTemplate.executeWithoutResult(status -> {
            jobRepository.findById(jobId).ifPresent(job -> {
                job.setStatus(IngestionJobStatus.FAILED);
                job.setPhase("FAILED");
                job.setErrorMessage(errorMessage);
                job.setFinishedAt(Instant.now());
                jobRepository.save(job);
            });

            repositoryRepository.findById(repositoryId).ifPresent(repo -> {
                if (persistedNewState) {
                    repo.setStatus(RepositoryStatus.COMPLETED_WITH_WARNINGS);
                } else {
                    repo.setStatus(resolveFallbackRepositoryStatus(repo, jobRepository));
                }
                repositoryRepository.save(repo);
            });
        });
        eventBroadcaster.publishError(
                jobId,
                IngestionEventBroadcaster.ERROR_CODE_INGESTION_FAILED,
                errorMessage
        );
    }

    private static String toSafeErrorMessage(RuntimeException ex) {
        if (ex instanceof ApiException apiEx && apiEx.getMessage() != null && !apiEx.getMessage().isBlank()) {
            return sanitizeErrorMessage(apiEx.getMessage());
        }
        String message = ex.getMessage();
        if (message != null && !message.isBlank() && message.length() <= 300) {
            return sanitizeErrorMessage(message);
        }
        return "Repository ingestion failed (" + ex.getClass().getSimpleName() + ").";
    }

    static String sanitizeErrorMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return "Repository ingestion failed.";
        }
        String collapsed = raw.replaceAll("\\s+", " ").trim();
        var matcher = SECRET_PATTERN.matcher(collapsed);
        StringBuilder sb = new StringBuilder(collapsed.length());
        while (matcher.find()) {
            String prefix = matcher.group("prefix");
            String kv = matcher.group("kv");
            if (prefix != null) {
                matcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(prefix) + "[REDACTED]");
            } else if (kv != null) {
                matcher.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(kv) + "[REDACTED]");
            } else {
                matcher.appendReplacement(sb, "[REDACTED]");
            }
        }
        matcher.appendTail(sb);
        String redacted = sb.toString();
        if (redacted.length() > MAX_ERROR_MESSAGE_LENGTH) {
            return redacted.substring(0, MAX_ERROR_MESSAGE_LENGTH - 3) + "...";
        }
        return redacted;
    }

    private record JobStartResult(
            JobContext context,
            IngestionEventBroadcaster.JobSnapshotPayload snapshot
    ) {
    }

    private record CompletionEvent(
            IngestionEventBroadcaster.JobSnapshotPayload snapshot,
            RepositorySummary repositorySummary
    ) {
    }

    private record JobContext(
            UUID jobId,
            UUID repositoryId,
            String slug,
            String owner,
            String name,
            String canonicalUrl,
            String defaultBranch,
            String previousCommitSha,
            Instant previousLastIndexedAt,
            int previousTotalFiles,
            int previousTotalChunks,
            boolean previousTruncated,
            IngestionJobStatus lastFinishedStatus,
            String lastFinishedCommitSha,
            boolean forceReindex
    ) {
    }

    private record FileChange(ExtractedFile extractedFile, UUID existingFileId) {
    }

    private record FileDiff(
            List<FileChange> changedFiles,
            List<UUID> unchangedFileIds,
            List<UUID> deletedFileIds,
            List<String> staleVectorIds
    ) {
    }

    private record PreparedFile(
            FileChange change,
            String language,
            List<CodeChunkingService.CodeChunkDatum> chunks
    ) {
    }
}
