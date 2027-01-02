package com.codearcheologist.ingestion;

import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Executes transient-error-prone ingestion operations (embedding upserts, stale vector deletes,
 * transient HTTP calls) with adaptive backoff honoring {@code Retry-After} headers and
 * GenAI/gRPC retry delay hints, failing fast on daily/non-recoverable quota exhaustion, and
 * falling back to exponential delay doubling with capped maximum backoff and bounded jitter.
 */
@Component
public class AdaptiveBackoffRunner {

    private static final Logger log = LoggerFactory.getLogger(AdaptiveBackoffRunner.class);
    private static final double JITTER_MIN = 0.8;
    private static final double JITTER_SPAN = 0.4;
    private static final int MAX_CAUSE_DEPTH = 12;
    private static final long MAX_RETRYABLE_DELAY_MS = 300_000L; // 5 minutes
    private static final BigDecimal MILLIS_PER_SECOND = BigDecimal.valueOf(1_000L);
    private static final BigDecimal MILLIS_PER_MINUTE = BigDecimal.valueOf(60_000L);
    private static final BigDecimal MILLIS_PER_HOUR = BigDecimal.valueOf(3_600_000L);
    private static final BigDecimal MAX_LONG_BD = BigDecimal.valueOf(Long.MAX_VALUE);
    private static final Pattern TRANSIENT_STATUS_CODE_PATTERN = Pattern.compile(
            "^(?:429|502|503|504)\\b|(?:http|status|code)\\s*[:=]?\\s*(?:429|502|503|504)\\b|\\(\\s*(?:429|502|503|504)\\s*\\)"
    );
    private static final Pattern RETRY_DELAY_JSON_PATTERN = Pattern.compile(
            "\"retryDelay\"\\s*:\\s*\"(\\d+(?:\\.\\d+)?)s\"",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern PLEASE_RETRY_IN_PATTERN = Pattern.compile(
            "Please retry in\\s+(?:(\\d+)h)?(?:(\\d+)m)?(\\d+(?:\\.\\d+)?)(ms|s)",
            Pattern.CASE_INSENSITIVE
    );

    private final int maxRetries;
    private final long initialBackoffMs;
    private final long maxBackoffMs;
    private final Sleeper sleeper;
    private final DoubleSupplier jitterSource;
    private final Clock clock;

    @Autowired
    public AdaptiveBackoffRunner(
            @Value("${ingestion.max-retries:5}") int maxRetries,
            @Value("${ingestion.initial-backoff-ms:500}") long initialBackoffMs,
            @Value("${ingestion.max-backoff-ms:30000}") long maxBackoffMs
    ) {
        this(
                maxRetries,
                initialBackoffMs,
                maxBackoffMs,
                Thread::sleep,
                () -> ThreadLocalRandom.current().nextDouble(),
                Clock.systemUTC()
        );
    }

    public AdaptiveBackoffRunner(
            int maxRetries,
            long initialBackoffMs,
            long maxBackoffMs,
            Sleeper sleeper,
            DoubleSupplier jitterSource,
            Clock clock
    ) {
        if (maxRetries < 0) {
            throw new IllegalArgumentException("maxRetries must be >= 0.");
        }
        if (initialBackoffMs < 0) {
            throw new IllegalArgumentException("initialBackoffMs must be >= 0.");
        }
        if (maxBackoffMs < initialBackoffMs) {
            throw new IllegalArgumentException("maxBackoffMs must be >= initialBackoffMs.");
        }
        if (sleeper == null || jitterSource == null || clock == null) {
            throw new IllegalArgumentException("sleeper, jitterSource, and clock must not be null.");
        }
        this.maxRetries = maxRetries;
        this.initialBackoffMs = initialBackoffMs;
        this.maxBackoffMs = maxBackoffMs;
        this.sleeper = sleeper;
        this.jitterSource = jitterSource;
        this.clock = clock;
    }

    /**
     * Runs {@code operation}, retrying retryable failures up to {@code maxRetries} times.
     */
    public void run(String operationName, Runnable operation, RetryListener listener) {
        execute(operationName, () -> {
            operation.run();
            return null;
        }, listener);
    }

    /**
     * Executes {@code operation}, retrying retryable failures up to {@code maxRetries} times.
     */
    public <T> T execute(String operationName, Supplier<T> operation, RetryListener listener) {
        int attempt = 0;
        while (true) {
            try {
                return operation.get();
            } catch (RuntimeException ex) {
                if (attempt >= maxRetries || !isRetryable(ex)) {
                    throw ex;
                }

                long delayMs = computeDelayMs(attempt, ex);
                int nextAttempt = attempt + 1;
                log.warn(
                        "Retrying {} (attempt {}/{}) after {} ms due to {}",
                        operationName,
                        nextAttempt,
                        maxRetries,
                        delayMs,
                        summarizeThrowable(ex)
                );

                if (listener != null) {
                    listener.onRetry(nextAttempt, delayMs, ex);
                }

                sleepQuietly(delayMs, operationName);
                attempt = nextAttempt;
            }
        }
    }

    /**
     * Computes the backoff delay for a failed attempt (0-indexed), preferring a valid
     * {@code Retry-After} header or GenAI/gRPC retry delay hint clamped to {@code [0, maxBackoffMs]}.
     */
    long computeDelayMs(int attempt, Throwable error) {
        OptionalLong retryAfterMs = extractRetryAfterMs(error);
        if (retryAfterMs.isPresent()) {
            return Math.min(maxBackoffMs, Math.max(0L, retryAfterMs.getAsLong()));
        }

        long baseDelay = computeExponentialBaseMs(attempt);
        if (baseDelay == 0L) {
            return 0L;
        }
        double rawJitter = clampUnit(jitterSource.getAsDouble());
        double multiplier = JITTER_MIN + (rawJitter * JITTER_SPAN);
        long jittered = Math.round(baseDelay * multiplier);
        return Math.min(maxBackoffMs, Math.max(0L, jittered));
    }

    private long computeExponentialBaseMs(int attempt) {
        if (initialBackoffMs == 0L || maxBackoffMs == 0L) {
            return 0L;
        }
        long delay = initialBackoffMs;
        for (int i = 0; i < attempt; i++) {
            if (delay >= maxBackoffMs / 2) {
                return maxBackoffMs;
            }
            delay *= 2;
        }
        return Math.min(delay, maxBackoffMs);
    }

    boolean isRetryable(Throwable error) {
        if (isNonRecoverableQuotaExhaustion(error)) {
            return false;
        }
        if (error instanceof ApiException apiEx) {
            ErrorCode code = apiEx.getErrorCode();
            if (code == ErrorCode.INVALID_REPOSITORY_URL
                    || code == ErrorCode.VALIDATION_ERROR
                    || code == ErrorCode.REPOSITORY_NOT_FOUND
                    || code == ErrorCode.CONVERSATION_NOT_FOUND
                    || code == ErrorCode.FILE_NOT_FOUND
                    || code == ErrorCode.NODE_NOT_FOUND
                    || code == ErrorCode.JOB_NOT_FOUND
                    || code == ErrorCode.GITHUB_REPO_UNAVAILABLE) {
                return false;
            }
            if (code == ErrorCode.GITHUB_RATE_LIMITED
                    || code == ErrorCode.TOO_MANY_REQUESTS) {
                return true;
            }
            // For VECTOR_STORE_ERROR / UPSTREAM_AI_ERROR inspect cause chain first so client 4xx fails fast.
            Throwable cause = apiEx.getCause();
            if (cause != null) {
                Boolean causeDecision = classifyCauseChain(cause);
                if (causeDecision != null) {
                    return causeDecision;
                }
            }
            return code == ErrorCode.VECTOR_STORE_ERROR || code == ErrorCode.UPSTREAM_AI_ERROR
                    ? matchesTransientMessage(apiEx.getMessage())
                    : false;
        }

        Boolean decision = classifyCauseChain(error);
        return Boolean.TRUE.equals(decision);
    }

    private Boolean classifyCauseChain(Throwable root) {
        Throwable current = root;
        int depth = 0;
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (current instanceof RestClientResponseException responseEx) {
                int status = responseEx.getStatusCode().value();
                return status == HttpStatus.TOO_MANY_REQUESTS.value() || status >= 500;
            }
            if (current instanceof ResourceAccessException
                    || current instanceof SocketTimeoutException
                    || current instanceof ConnectException) {
                return true;
            }
            if (isRetryableGrpcStatus(current)) {
                return true;
            }
            if (isNonRetryableGrpcStatus(current)) {
                return false;
            }
            if (matchesTransientMessage(current.getMessage())) {
                return true;
            }
            current = current.getCause();
            depth++;
        }
        return null;
    }

    OptionalLong extractRetryAfterMs(Throwable root) {
        Throwable current = root;
        int depth = 0;
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (current instanceof RestClientResponseException responseEx) {
                HttpHeaders headers = responseEx.getResponseHeaders();
                if (headers != null) {
                    String headerValue = headers.getFirst(HttpHeaders.RETRY_AFTER);
                    OptionalLong parsed = parseRetryAfterHeader(headerValue, clock.instant());
                    if (parsed.isPresent()) {
                        return parsed;
                    }
                }
            }
            current = current.getCause();
            depth++;
        }

        current = root;
        depth = 0;
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            OptionalLong parsed = parseMessageRetryDelayMs(current.getMessage());
            if (parsed.isPresent()) {
                return parsed;
            }
            current = current.getCause();
            depth++;
        }
        return OptionalLong.empty();
    }

    private static boolean isNonRecoverableQuotaExhaustion(Throwable root) {
        Throwable current = root;
        int depth = 0;
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (matchesNonRecoverableQuotaMessage(current.getMessage())) {
                return true;
            }
            current = current.getCause();
            depth++;
        }
        return false;
    }

    private static boolean matchesNonRecoverableQuotaMessage(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("perday")
                || lower.contains("per_day")
                || lower.contains("per day limit exceeded")
                || lower.contains("requests per day")
                || lower.contains("daily limit")
                || lower.contains("daily quota")
                || hasExcessiveRetryDelay(message);
    }

    private static boolean hasExcessiveRetryDelay(String message) {
        Matcher jsonMatcher = RETRY_DELAY_JSON_PATTERN.matcher(message);
        while (jsonMatcher.find()) {
            OptionalLong delay = toMillisRoundedUp(new BigDecimal(jsonMatcher.group(1)), true);
            if (delay.isPresent() && delay.getAsLong() > MAX_RETRYABLE_DELAY_MS) {
                return true;
            }
        }
        Matcher textMatcher = PLEASE_RETRY_IN_PATTERN.matcher(message);
        while (textMatcher.find()) {
            OptionalLong delay = parsePleaseRetryIn(textMatcher);
            if (delay.isPresent() && delay.getAsLong() > MAX_RETRYABLE_DELAY_MS) {
                return true;
            }
        }
        return false;
    }

    static OptionalLong parseMessageRetryDelayMs(String message) {
        if (message == null || message.isBlank()) {
            return OptionalLong.empty();
        }
        Matcher textMatcher = PLEASE_RETRY_IN_PATTERN.matcher(message);
        if (textMatcher.find()) {
            OptionalLong parsed = parsePleaseRetryIn(textMatcher);
            if (parsed.isPresent()) {
                return parsed;
            }
        }
        Matcher jsonMatcher = RETRY_DELAY_JSON_PATTERN.matcher(message);
        if (jsonMatcher.find()) {
            return toMillisRoundedUp(new BigDecimal(jsonMatcher.group(1)), true);
        }
        return OptionalLong.empty();
    }

    private static OptionalLong parsePleaseRetryIn(Matcher matcher) {
        String hoursGroup = matcher.group(1);
        String minutesGroup = matcher.group(2);
        String amountGroup = matcher.group(3);
        String unitGroup = matcher.group(4);

        boolean isSeconds = "s".equalsIgnoreCase(unitGroup);
        BigDecimal totalMillis = isSeconds
                ? new BigDecimal(amountGroup).multiply(MILLIS_PER_SECOND)
                : new BigDecimal(amountGroup);
        if (hoursGroup != null) {
            totalMillis = totalMillis.add(new BigDecimal(hoursGroup).multiply(MILLIS_PER_HOUR));
        }
        if (minutesGroup != null) {
            totalMillis = totalMillis.add(new BigDecimal(minutesGroup).multiply(MILLIS_PER_MINUTE));
        }
        return toMillisRoundedUp(totalMillis, false);
    }

    private static OptionalLong toMillisRoundedUp(BigDecimal value, boolean isSeconds) {
        if (value.signum() < 0) {
            return OptionalLong.empty();
        }
        BigDecimal millis = isSeconds ? value.multiply(MILLIS_PER_SECOND) : value;
        BigDecimal rounded = millis.setScale(0, RoundingMode.CEILING);
        if (rounded.compareTo(MAX_LONG_BD) >= 0) {
            return OptionalLong.of(Long.MAX_VALUE);
        }
        return OptionalLong.of(rounded.longValueExact());
    }

    static OptionalLong parseRetryAfterHeader(String headerValue, Instant now) {
        if (headerValue == null || headerValue.isBlank()) {
            return OptionalLong.empty();
        }
        String trimmed = headerValue.trim();

        // Delta-seconds format (RFC 9110 §10.2.3)
        try {
            long seconds = Long.parseLong(trimmed);
            if (seconds < 0) {
                return OptionalLong.empty();
            }
            if (seconds > Long.MAX_VALUE / 1000L) {
                return OptionalLong.of(Long.MAX_VALUE);
            }
            return OptionalLong.of(seconds * 1000L);
        } catch (NumberFormatException ignored) {
            // Try HTTP-date format below.
        }

        try {
            Instant retryAt = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            long millis = Duration.between(now, retryAt).toMillis();
            return OptionalLong.of(Math.max(0L, millis));
        } catch (DateTimeParseException ignored) {
            return OptionalLong.empty();
        }
    }

    private static boolean isRetryableGrpcStatus(Throwable error) {
        if (!"StatusRuntimeException".equals(error.getClass().getSimpleName())
                && !"StatusException".equals(error.getClass().getSimpleName())) {
            return false;
        }
        String msg = error.getMessage();
        if (msg == null) {
            return false;
        }
        String upper = msg.toUpperCase(Locale.ROOT);
        return upper.startsWith("RESOURCE_EXHAUSTED")
                || upper.startsWith("UNAVAILABLE")
                || upper.startsWith("DEADLINE_EXCEEDED")
                || upper.startsWith("ABORTED")
                || upper.startsWith("INTERNAL");
    }

    private static boolean isNonRetryableGrpcStatus(Throwable error) {
        if (!"StatusRuntimeException".equals(error.getClass().getSimpleName())
                && !"StatusException".equals(error.getClass().getSimpleName())) {
            return false;
        }
        String msg = error.getMessage();
        if (msg == null) {
            return false;
        }
        String upper = msg.toUpperCase(Locale.ROOT);
        return upper.startsWith("INVALID_ARGUMENT")
                || upper.startsWith("UNAUTHENTICATED")
                || upper.startsWith("PERMISSION_DENIED")
                || upper.startsWith("NOT_FOUND");
    }

    private static boolean matchesTransientMessage(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("rate limit")
                || lower.contains("too many requests")
                || lower.contains("resource exhausted")
                || lower.contains("resource_exhausted")
                || lower.contains("temporarily unavailable")
                || lower.contains("service unavailable")
                || lower.contains("bad gateway")
                || lower.contains("gateway timeout")
                || lower.contains("timed out")
                || lower.contains("timeout")
                || TRANSIENT_STATUS_CODE_PATTERN.matcher(lower).find();
    }

    private void sleepQuietly(long delayMs, String operationName) {
        if (delayMs <= 0L) {
            return;
        }
        try {
            sleeper.sleep(delayMs);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Retry backoff interrupted during " + operationName + ".", ex);
        }
    }

    private static double clampUnit(double value) {
        if (Double.isNaN(value) || value < 0.0) {
            return 0.0;
        }
        return Math.min(1.0, value);
    }

    private static String summarizeThrowable(Throwable error) {
        Throwable cause = error.getCause();
        if (cause != null && error instanceof ApiException) {
            return error.getClass().getSimpleName() + " (" + cause.getClass().getSimpleName() + ")";
        }
        return error.getClass().getSimpleName();
    }

    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    @FunctionalInterface
    public interface RetryListener {
        void onRetry(int attempt, long delayMs, Throwable error);
    }
}
