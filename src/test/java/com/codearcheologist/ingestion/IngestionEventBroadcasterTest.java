package com.codearcheologist.ingestion;

import com.codearcheologist.dto.RepositorySummary;
import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.IngestionWarningCode;
import com.codearcheologist.model.RepositoryStatus;
import com.codearcheologist.repository.IngestionJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IngestionEventBroadcasterTest {

    private static final long INTERVAL_NANOS = 250_000_000L;

    @Mock
    private IngestionJobRepository jobRepository;

    private AtomicLong clockNanos;
    private Deque<RecordingSseEmitter> emitterQueue;
    private IngestionEventBroadcaster broadcaster;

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
        clockNanos = new AtomicLong(1_000_000_000L);
        emitterQueue = new ArrayDeque<>();
        broadcaster = new IngestionEventBroadcaster(
                jobRepository,
                new TransactionTemplate(txManager),
                600_000L,
                INTERVAL_NANOS,
                clockNanos::get,
                () -> {
                    RecordingSseEmitter next = emitterQueue.poll();
                    return next != null ? next : new RecordingSseEmitter(false);
                }
        );
    }

    @Test
    void subscribeThrowsJobNotFoundWhenJobMissing() {
        UUID missingId = UUID.randomUUID();
        when(jobRepository.findById(missingId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> broadcaster.subscribe(missingId))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.JOB_NOT_FOUND);
    }

    @Test
    void subscribeToCompletedJobImmediatelyEmitsSnapshotThenDoneAndCompletes() {
        UUID jobId = UUID.randomUUID();
        IngestionJob job = job(jobId, IngestionJobStatus.READY, "DONE", RepositoryStatus.READY);
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        RecordingSseEmitter emitter = new RecordingSseEmitter(false);
        emitterQueue.add(emitter);

        broadcaster.subscribe(jobId);

        assertThat(emitter.eventNames()).containsExactly("snapshot", "done");
        assertThat(emitter.completed).isTrue();
        assertThat(broadcaster.activeSubscriberCount(jobId)).isZero();
        assertThat(emitter.rawEvents.get(1)).contains("owner/repo");
    }

    @Test
    void subscribeToCompletedWithWarningsJobEmitsSnapshotThenDoneAndCompletes() {
        UUID jobId = UUID.randomUUID();
        IngestionJob job = job(jobId, IngestionJobStatus.COMPLETED_WITH_WARNINGS, "DONE",
                RepositoryStatus.COMPLETED_WITH_WARNINGS);
        job.setWarningCount(2);
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        RecordingSseEmitter emitter = new RecordingSseEmitter(false);
        emitterQueue.add(emitter);

        broadcaster.subscribe(jobId);

        assertThat(emitter.eventNames()).containsExactly("snapshot", "done");
        assertThat(emitter.completed).isTrue();
        assertThat(broadcaster.activeSubscriberCount(jobId)).isZero();
    }

    @Test
    void subscribeToFailedJobImmediatelyEmitsSnapshotThenErrorAndCompletes() {
        UUID jobId = UUID.randomUUID();
        IngestionJob job = job(jobId, IngestionJobStatus.FAILED, "FAILED", RepositoryStatus.FAILED);
        job.setErrorMessage("GitHub API returned 404.");
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        RecordingSseEmitter emitter = new RecordingSseEmitter(false);
        emitterQueue.add(emitter);

        broadcaster.subscribe(jobId);

        assertThat(emitter.eventNames()).containsExactly("snapshot", "error");
        assertThat(emitter.rawEvents.get(1)).contains("INGESTION_FAILED");
        assertThat(emitter.rawEvents.get(1)).contains("GitHub API returned 404.");
        assertThat(emitter.completed).isTrue();
        assertThat(broadcaster.activeSubscriberCount(jobId)).isZero();
    }

    @Test
    void activeSubscriptionStreamsThrottledProgressWarningsAndClosesOnDone() {
        UUID jobId = UUID.randomUUID();
        IngestionJob job = job(jobId, IngestionJobStatus.INDEXING, "EMBEDDING", RepositoryStatus.INDEXING);
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(job));
        RecordingSseEmitter emitter = new RecordingSseEmitter(false);
        emitterQueue.add(emitter);

        broadcaster.subscribe(jobId);
        assertThat(emitter.eventNames()).containsExactly("snapshot");
        assertThat(broadcaster.activeSubscriberCount(jobId)).isEqualTo(1);

        // First unforced progress emits immediately; next burst inside 250ms is throttled.
        broadcaster.publishProgress(snapshot(jobId, IngestionJobStatus.INDEXING, "EMBEDDING", 10), false);
        clockNanos.addAndGet(100_000_000L);
        broadcaster.publishProgress(snapshot(jobId, IngestionJobStatus.INDEXING, "EMBEDDING", 20), false);

        // Advancing past 250ms allows another progress event.
        clockNanos.addAndGet(200_000_000L);
        broadcaster.publishProgress(snapshot(jobId, IngestionJobStatus.INDEXING, "EMBEDDING", 30), false);

        // Forced phase-change progress bypasses throttle immediately.
        clockNanos.addAndGet(10_000_000L);
        broadcaster.publishProgress(snapshot(jobId, IngestionJobStatus.INDEXING, "PERSISTING", 30), true);

        // Warnings always emit immediately.
        broadcaster.publishWarning(jobId, "big.js", IngestionWarningCode.FILE_TOO_LARGE, "Skipped large file.");

        // Terminal done closes stream and clears active subscribers.
        RepositorySummary summary = RepositorySummary.from(job.getRepository());
        broadcaster.publishDone(snapshot(jobId, IngestionJobStatus.READY, "DONE", 30), summary);

        assertThat(emitter.eventNames()).containsExactly(
                "snapshot", "progress", "progress", "progress", "warning", "done"
        );
        assertThat(emitter.completed).isTrue();
        assertThat(broadcaster.activeSubscriberCount(jobId)).isZero();
        assertThat(broadcaster.totalChannelCount()).isZero();
    }

    @Test
    void subscribeHandlesRaceWhereJobCompletesBetweenInitialReadAndRecheck() {
        UUID jobId = UUID.randomUUID();
        IngestionJob active = job(jobId, IngestionJobStatus.INDEXING, "PERSISTING", RepositoryStatus.INDEXING);
        IngestionJob completed = job(jobId, IngestionJobStatus.READY, "DONE", RepositoryStatus.READY);
        when(jobRepository.findById(jobId))
                .thenReturn(Optional.of(active))
                .thenReturn(Optional.of(completed));

        RecordingSseEmitter emitter = new RecordingSseEmitter(false);
        emitterQueue.add(emitter);

        broadcaster.subscribe(jobId);

        assertThat(emitter.eventNames()).containsExactly("snapshot", "done");
        assertThat(emitter.completed).isTrue();
        assertThat(broadcaster.activeSubscriberCount(jobId)).isZero();
    }

    @Test
    void disconnectedSubscriberIsCleanedUpWithoutBreakingHealthySubscribers() {
        UUID jobId = UUID.randomUUID();
        IngestionJob active = job(jobId, IngestionJobStatus.INDEXING, "EMBEDDING", RepositoryStatus.INDEXING);
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(active));

        RecordingSseEmitter broken = new RecordingSseEmitter(true);
        RecordingSseEmitter healthy = new RecordingSseEmitter(false);
        emitterQueue.add(broken);
        emitterQueue.add(healthy);

        // Fail on the progress send (let snapshot succeed)
        broken.failAfterSends = 1;
        broadcaster.subscribe(jobId);
        broadcaster.subscribe(jobId);
        assertThat(broadcaster.activeSubscriberCount(jobId)).isEqualTo(2);

        broadcaster.publishProgress(snapshot(jobId, IngestionJobStatus.INDEXING, "EMBEDDING", 5), true);

        assertThat(broadcaster.activeSubscriberCount(jobId)).isEqualTo(1);
        assertThat(healthy.eventNames()).containsExactly("snapshot", "progress");

        broadcaster.publishError(jobId, "INGESTION_FAILED", "Embedding failed.");
        assertThat(healthy.eventNames()).containsExactly("snapshot", "progress", "error");
        assertThat(healthy.completed).isTrue();
        assertThat(broadcaster.activeSubscriberCount(jobId)).isZero();
        assertThat(broadcaster.totalChannelCount()).isZero();
    }

    @Test
    void timeoutCallbackRemovesSubscriberAndCompletesEmitter() {
        UUID jobId = UUID.randomUUID();
        IngestionJob active = job(jobId, IngestionJobStatus.PARSING, "CHUNKING", RepositoryStatus.INDEXING);
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(active));

        RecordingSseEmitter emitter = new RecordingSseEmitter(false);
        emitterQueue.add(emitter);

        broadcaster.subscribe(jobId);
        assertThat(broadcaster.activeSubscriberCount(jobId)).isEqualTo(1);

        emitter.triggerTimeout();

        assertThat(emitter.completed).isTrue();
        assertThat(broadcaster.activeSubscriberCount(jobId)).isZero();
        assertThat(broadcaster.totalChannelCount()).isZero();
    }

    @Test
    void emitterRuntimeExceptionDoesNotPropagateAndCleansUpChannel() {
        UUID jobId = UUID.randomUUID();
        IngestionJob active = job(jobId, IngestionJobStatus.INDEXING, "EMBEDDING", RepositoryStatus.INDEXING);
        when(jobRepository.findById(jobId)).thenReturn(Optional.of(active));

        RecordingSseEmitter exploding = new RecordingSseEmitter(false);
        exploding.runtimeExceptionOnSend = new IllegalArgumentException("Simulated serialization failure");
        exploding.failAfterSends = 1;
        emitterQueue.add(exploding);

        broadcaster.subscribe(jobId);
        assertThat(broadcaster.activeSubscriberCount(jobId)).isEqualTo(1);

        broadcaster.publishProgress(snapshot(jobId, IngestionJobStatus.INDEXING, "EMBEDDING", 5), true);

        assertThat(exploding.completed).isTrue();
        assertThat(broadcaster.activeSubscriberCount(jobId)).isZero();
        assertThat(broadcaster.totalChannelCount()).isZero();
    }

    private static IngestionJob job(
            UUID jobId,
            IngestionJobStatus jobStatus,
            String phase,
            RepositoryStatus repoStatus
    ) {
        IndexedRepository repo = new IndexedRepository(
                "owner/repo", "Owner", "Repo", "https://github.com/Owner/Repo", "main"
        );
        ReflectionTestUtils.setField(repo, "id", UUID.randomUUID());
        repo.setStatus(repoStatus);
        repo.setLatestCommitSha("abc1234");
        repo.setLastIndexedAt(Instant.parse("2027-01-02T12:00:00Z"));

        IngestionJob job = new IngestionJob(repo, false);
        ReflectionTestUtils.setField(job, "id", jobId);
        job.setStatus(jobStatus);
        job.setPhase(phase);
        return job;
    }

    private static IngestionEventBroadcaster.JobSnapshotPayload snapshot(
            UUID jobId,
            IngestionJobStatus status,
            String phase,
            int chunksIndexed
    ) {
        return new IngestionEventBroadcaster.JobSnapshotPayload(
                jobId, status, phase, 10, 10, 0, 0, 30, chunksIndexed, 0, false
        );
    }

    private static final class RecordingSseEmitter extends SseEmitter {
        private final boolean throwOnSend;
        private RuntimeException runtimeExceptionOnSend;
        private int failAfterSends = 0;
        private int sendCount = 0;
        private boolean completed = false;
        private Runnable timeoutCallback;
        private final List<String> rawEvents = new ArrayList<>();

        private RecordingSseEmitter(boolean throwOnSend) {
            super(600_000L);
            this.throwOnSend = throwOnSend;
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            sendCount++;
            if (sendCount > failAfterSends) {
                if (runtimeExceptionOnSend != null) {
                    throw runtimeExceptionOnSend;
                }
                if (throwOnSend) {
                    throw new IOException("Client disconnected");
                }
            }
            Set<ResponseBodyEmitter.DataWithMediaType> parts = builder.build();
            StringBuilder sb = new StringBuilder();
            for (ResponseBodyEmitter.DataWithMediaType part : parts) {
                sb.append(part.getData());
            }
            rawEvents.add(sb.toString());
        }

        @Override
        public void complete() {
            completed = true;
        }

        @Override
        public synchronized void onTimeout(Runnable callback) {
            this.timeoutCallback = callback;
        }

        void triggerTimeout() {
            if (timeoutCallback != null) {
                timeoutCallback.run();
            }
        }

        List<String> eventNames() {
            return rawEvents.stream()
                    .map(raw -> {
                        int idx = raw.indexOf("event:");
                        int end = raw.indexOf('\n', idx);
                        return raw.substring(idx + "event:".length(), end).trim();
                    })
                    .toList();
        }
    }
}
