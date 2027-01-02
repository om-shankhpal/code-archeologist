package com.codearcheologist.ingestion;

import com.codearcheologist.dto.RepositorySummary;
import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.IngestionWarningCode;
import com.codearcheologist.repository.IngestionJobRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Streams live {@link IngestionJob} updates over Server-Sent Events (SSE) with immediate
 * snapshot replay on connect, ~4/sec progress throttling, terminal event closure, and safe
 * cleanup on disconnect or timeout.
 */
@Component
public class IngestionEventBroadcaster {

    public static final long DEFAULT_EMITTER_TIMEOUT_MS = 600_000L;
    public static final long DEFAULT_PROGRESS_INTERVAL_NANOS = 250_000_000L;
    public static final String EVENT_SNAPSHOT = "snapshot";
    public static final String EVENT_PROGRESS = "progress";
    public static final String EVENT_WARNING = "warning";
    public static final String EVENT_DONE = "done";
    public static final String EVENT_ERROR = "error";
    public static final String ERROR_CODE_INGESTION_FAILED = "INGESTION_FAILED";

    private static final Logger log = LoggerFactory.getLogger(IngestionEventBroadcaster.class);

    private final IngestionJobRepository jobRepository;
    private final TransactionTemplate readOnlyTransactionTemplate;
    private final long emitterTimeoutMs;
    private final long progressIntervalNanos;
    private final LongSupplier nanoTimeSource;
    private final Supplier<SseEmitter> emitterFactory;

    private final ConcurrentHashMap<UUID, JobChannel> channelsByJob = new ConcurrentHashMap<>();

    @Autowired
    public IngestionEventBroadcaster(
            IngestionJobRepository jobRepository,
            PlatformTransactionManager transactionManager
    ) {
        this(
                jobRepository,
                createReadOnlyTemplate(transactionManager),
                DEFAULT_EMITTER_TIMEOUT_MS,
                DEFAULT_PROGRESS_INTERVAL_NANOS,
                System::nanoTime,
                () -> new SseEmitter(DEFAULT_EMITTER_TIMEOUT_MS)
        );
    }

    public IngestionEventBroadcaster(
            IngestionJobRepository jobRepository,
            TransactionTemplate readOnlyTransactionTemplate,
            long emitterTimeoutMs,
            long progressIntervalNanos,
            LongSupplier nanoTimeSource,
            Supplier<SseEmitter> emitterFactory
    ) {
        this.jobRepository = jobRepository;
        this.readOnlyTransactionTemplate = readOnlyTransactionTemplate;
        this.emitterTimeoutMs = emitterTimeoutMs;
        this.progressIntervalNanos = progressIntervalNanos;
        this.nanoTimeSource = nanoTimeSource;
        this.emitterFactory = emitterFactory;
    }

    /**
     * Returns an inert broadcaster for unit tests that do not exercise SSE delivery.
     */
    public static IngestionEventBroadcaster noop() {
        return new IngestionEventBroadcaster(
                null,
                null,
                DEFAULT_EMITTER_TIMEOUT_MS,
                DEFAULT_PROGRESS_INTERVAL_NANOS,
                System::nanoTime,
                () -> new SseEmitter(DEFAULT_EMITTER_TIMEOUT_MS)
        );
    }

    private static TransactionTemplate createReadOnlyTemplate(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        return template;
    }

    /**
     * Subscribes a client to {@code jobId}. Immediately emits a {@code snapshot} event and, if
     * the job is already terminal, follows immediately with {@code done} or {@code error} and
     * completes the stream.
     *
     * @throws ApiException with {@link ErrorCode#JOB_NOT_FOUND} when {@code jobId} does not exist
     */
    public SseEmitter subscribe(UUID jobId) {
        JobState initialState = loadJobState(jobId);
        SseEmitter emitter = emitterFactory.get();
        Subscriber subscriber = new Subscriber(emitter);

        if (!initialState.snapshot().status().isActive()) {
            replayTerminalState(subscriber, initialState);
            return emitter;
        }

        // Register and send initial snapshot atomically under the per-subscriber lock so
        // snapshot is guaranteed to precede any concurrent progress/warning/done/error event.
        emitter.onCompletion(() -> removeSubscriber(jobId, subscriber));
        emitter.onTimeout(() -> {
            removeSubscriber(jobId, subscriber);
            completeQuietly(subscriber);
        });
        emitter.onError(ex -> {
            removeSubscriber(jobId, subscriber);
            subscriber.closed.set(true);
        });

        synchronized (subscriber) {
            registerSubscriber(jobId, subscriber);
            if (!sendEventUnlocked(jobId, subscriber, EVENT_SNAPSHOT, initialState.snapshot(), false)) {
                removeSubscriber(jobId, subscriber);
                return emitter;
            }
        }

        // Re-check DB state outside the lock in case the job completed right before registration.
        JobState latestState = loadJobState(jobId);
        if (!latestState.snapshot().status().isActive()) {
            removeSubscriber(jobId, subscriber);
            sendTerminalEvent(subscriber, latestState);
        }
        return emitter;
    }

    /**
     * Broadcasts a {@code progress} event to active subscribers of {@code snapshot.jobId()}.
     * When {@code force} is {@code false}, updates are throttled to at most one per
     * {@code progressIntervalNanos} (default 250 ms, ~4 updates/sec).
     */
    public void publishProgress(JobSnapshotPayload snapshot, boolean force) {
        if (snapshot == null) {
            return;
        }
        UUID jobId = snapshot.jobId();
        JobChannel channel = channelsByJob.get(jobId);
        if (channel == null || channel.subscribers.isEmpty()) {
            return;
        }
        if (!channel.tryAcquireProgressSlot(force, nanoTimeSource.getAsLong(), progressIntervalNanos)) {
            return;
        }
        broadcast(jobId, channel, EVENT_PROGRESS, snapshot);
    }

    /**
     * Broadcasts a {@code warning} event immediately to active subscribers.
     */
    public void publishWarning(UUID jobId, String filePath, IngestionWarningCode code, String message) {
        if (jobId == null || code == null) {
            return;
        }
        JobChannel channel = channelsByJob.get(jobId);
        if (channel == null || channel.subscribers.isEmpty()) {
            return;
        }
        broadcast(jobId, channel, EVENT_WARNING, new JobWarningPayload(filePath, code.name(), message));
    }

    /**
     * Broadcasts a terminal {@code done} event and closes all active subscriber streams for the job.
     */
    public void publishDone(JobSnapshotPayload snapshot, RepositorySummary repositorySummary) {
        if (snapshot == null) {
            return;
        }
        UUID jobId = snapshot.jobId();
        JobChannel channel = channelsByJob.remove(jobId);
        if (channel == null || channel.subscribers.isEmpty()) {
            return;
        }
        JobDonePayload payload = JobDonePayload.from(snapshot, repositorySummary);
        for (Subscriber subscriber : channel.subscribers) {
            sendEvent(jobId, subscriber, EVENT_DONE, payload, true);
        }
    }

    /**
     * Broadcasts a terminal {@code error} event and closes all active subscriber streams for the job.
     */
    public void publishError(UUID jobId, String code, String message) {
        if (jobId == null) {
            return;
        }
        JobChannel channel = channelsByJob.remove(jobId);
        if (channel == null || channel.subscribers.isEmpty()) {
            return;
        }
        JobErrorPayload payload = new JobErrorPayload(
                code != null && !code.isBlank() ? code : ERROR_CODE_INGESTION_FAILED,
                message != null && !message.isBlank() ? message : "Repository ingestion failed."
        );
        for (Subscriber subscriber : channel.subscribers) {
            sendEvent(jobId, subscriber, EVENT_ERROR, payload, true);
        }
    }

    int activeSubscriberCount(UUID jobId) {
        JobChannel channel = channelsByJob.get(jobId);
        return channel == null ? 0 : channel.subscribers.size();
    }

    int totalChannelCount() {
        return channelsByJob.size();
    }

    long getEmitterTimeoutMs() {
        return emitterTimeoutMs;
    }

    private void registerSubscriber(UUID jobId, Subscriber subscriber) {
        channelsByJob.compute(jobId, (id, existing) -> {
            JobChannel channel = existing != null ? existing : new JobChannel();
            channel.subscribers.add(subscriber);
            return channel;
        });
    }

    private void removeSubscriber(UUID jobId, Subscriber subscriber) {
        channelsByJob.computeIfPresent(jobId, (id, channel) -> {
            channel.subscribers.remove(subscriber);
            return channel.subscribers.isEmpty() ? null : channel;
        });
    }

    private void broadcast(UUID jobId, JobChannel channel, String eventName, Object payload) {
        for (Subscriber subscriber : channel.subscribers) {
            if (!sendEvent(jobId, subscriber, eventName, payload, false)) {
                removeSubscriber(jobId, subscriber);
            }
        }
    }

    private void replayTerminalState(Subscriber subscriber, JobState state) {
        UUID jobId = state.snapshot().jobId();
        synchronized (subscriber) {
            if (!sendEventUnlocked(jobId, subscriber, EVENT_SNAPSHOT, state.snapshot(), false)) {
                return;
            }
            sendTerminalEventUnlocked(subscriber, state);
        }
    }

    private void sendTerminalEvent(Subscriber subscriber, JobState state) {
        synchronized (subscriber) {
            sendTerminalEventUnlocked(subscriber, state);
        }
    }

    private void sendTerminalEventUnlocked(Subscriber subscriber, JobState state) {
        UUID jobId = state.snapshot().jobId();
        if (state.snapshot().status() == IngestionJobStatus.FAILED) {
            String message = state.errorMessage() != null && !state.errorMessage().isBlank()
                    ? state.errorMessage()
                    : "Repository ingestion failed.";
            sendEventUnlocked(
                    jobId,
                    subscriber,
                    EVENT_ERROR,
                    new JobErrorPayload(ERROR_CODE_INGESTION_FAILED, message),
                    true
            );
        } else {
            sendEventUnlocked(
                    jobId,
                    subscriber,
                    EVENT_DONE,
                    JobDonePayload.from(state.snapshot(), state.repositorySummary()),
                    true
            );
        }
    }

    private boolean sendEvent(UUID jobId, Subscriber subscriber, String eventName, Object payload, boolean complete) {
        synchronized (subscriber) {
            return sendEventUnlocked(jobId, subscriber, eventName, payload, complete);
        }
    }

    private boolean sendEventUnlocked(
            UUID jobId,
            Subscriber subscriber,
            String eventName,
            Object payload,
            boolean complete
    ) {
        if (subscriber.closed.get()) {
            return false;
        }
        try {
            subscriber.emitter.send(SseEmitter.event()
                    .name(eventName)
                    .data(payload));
            if (complete) {
                subscriber.closed.set(true);
                subscriber.emitter.complete();
            }
            return true;
        } catch (IOException | RuntimeException ex) {
            log.debug("Closing unreachable SSE subscriber for job {} during {} event.", jobId, eventName, ex);
            subscriber.closed.set(true);
            completeQuietly(subscriber);
            return false;
        }
    }

    private void completeQuietly(Subscriber subscriber) {
        subscriber.closed.set(true);
        try {
            subscriber.emitter.complete();
        } catch (Exception ignored) {
            // Emitter was already completed or disconnected.
        }
    }

    private JobState loadJobState(UUID jobId) {
        if (jobRepository == null || readOnlyTransactionTemplate == null) {
            throw new IllegalStateException("IngestionEventBroadcaster is not configured with JPA repositories.");
        }
        return readOnlyTransactionTemplate.execute(status -> {
            IngestionJob job = jobRepository.findById(jobId)
                    .orElseThrow(() -> new ApiException(
                            ErrorCode.JOB_NOT_FOUND,
                            "Ingestion job not found."
                    ));
            JobSnapshotPayload snapshot = JobSnapshotPayload.from(job);
            RepositorySummary repositorySummary = null;
            if (snapshot.status() == IngestionJobStatus.READY
                    || snapshot.status() == IngestionJobStatus.COMPLETED_WITH_WARNINGS) {
                IndexedRepository repo = job.getRepository();
                if (repo != null) {
                    repositorySummary = RepositorySummary.from(repo);
                }
            }
            return new JobState(snapshot, repositorySummary, job.getErrorMessage());
        });
    }

    private record JobState(
            JobSnapshotPayload snapshot,
            RepositorySummary repositorySummary,
            String errorMessage
    ) {
    }

    private static final class JobChannel {
        private final CopyOnWriteArrayList<Subscriber> subscribers = new CopyOnWriteArrayList<>();
        private boolean progressSent;
        private long lastProgressSentNanos;

        synchronized boolean tryAcquireProgressSlot(boolean force, long nowNanos, long minIntervalNanos) {
            if (force) {
                progressSent = true;
                lastProgressSentNanos = nowNanos;
                return true;
            }
            if (progressSent && (nowNanos - lastProgressSentNanos < minIntervalNanos)) {
                return false;
            }
            progressSent = true;
            lastProgressSentNanos = nowNanos;
            return true;
        }
    }

    private static final class Subscriber {
        private final SseEmitter emitter;
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private Subscriber(SseEmitter emitter) {
            this.emitter = emitter;
        }
    }

    public record JobSnapshotPayload(
            UUID jobId,
            IngestionJobStatus status,
            String phase,
            int filesDiscovered,
            int filesProcessed,
            int filesSkipped,
            int filesUnchanged,
            int chunksTotal,
            int chunksIndexed,
            int warningCount,
            boolean isTruncated
    ) {
        public static JobSnapshotPayload from(IngestionJob job) {
            return new JobSnapshotPayload(
                    job.getId(),
                    job.getStatus(),
                    job.getPhase(),
                    job.getFilesDiscovered(),
                    job.getFilesProcessed(),
                    job.getFilesSkipped(),
                    job.getFilesUnchanged(),
                    job.getChunksTotal(),
                    job.getChunksIndexed(),
                    job.getWarningCount(),
                    job.isTruncated()
            );
        }
    }

    public record JobWarningPayload(
            String filePath,
            String code,
            String message
    ) {
    }

    public record JobDonePayload(
            UUID jobId,
            IngestionJobStatus status,
            String phase,
            int filesDiscovered,
            int filesProcessed,
            int filesSkipped,
            int filesUnchanged,
            int chunksTotal,
            int chunksIndexed,
            int warningCount,
            boolean isTruncated,
            RepositorySummary repositorySummary
    ) {
        public static JobDonePayload from(JobSnapshotPayload snapshot, RepositorySummary repositorySummary) {
            return new JobDonePayload(
                    snapshot.jobId(),
                    snapshot.status(),
                    snapshot.phase(),
                    snapshot.filesDiscovered(),
                    snapshot.filesProcessed(),
                    snapshot.filesSkipped(),
                    snapshot.filesUnchanged(),
                    snapshot.chunksTotal(),
                    snapshot.chunksIndexed(),
                    snapshot.warningCount(),
                    snapshot.isTruncated(),
                    repositorySummary
            );
        }
    }

    public record JobErrorPayload(
            String code,
            String message
    ) {
    }
}
