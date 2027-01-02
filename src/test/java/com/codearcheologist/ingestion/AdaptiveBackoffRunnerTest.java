package com.codearcheologist.ingestion;

import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdaptiveBackoffRunnerTest {

    private static final Instant FIXED_NOW = Instant.parse("2027-01-02T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @Test
    void returnsImmediatelyWithoutSleepingWhenFirstAttemptSucceeds() {
        List<Long> sleeps = new ArrayList<>();
        List<Integer> attempts = new ArrayList<>();
        AdaptiveBackoffRunner runner = new AdaptiveBackoffRunner(
                3, 100, 1000, sleeps::add, () -> 0.5, FIXED_CLOCK
        );

        String result = runner.execute("op", () -> "ok", (attempt, delay, err) -> attempts.add(attempt));

        assertThat(result).isEqualTo("ok");
        assertThat(sleeps).isEmpty();
        assertThat(attempts).isEmpty();
    }

    @Test
    void retriesTransient429And5xxWithExponentialBackoffAndJitter() {
        List<Long> sleeps = new ArrayList<>();
        List<Integer> attempts = new ArrayList<>();
        // jitterSource = 0.5 -> multiplier = 0.8 + 0.5 * 0.4 = 1.0 (exact base exponential)
        AdaptiveBackoffRunner runner = new AdaptiveBackoffRunner(
                4, 100, 350, sleeps::add, () -> 0.5, FIXED_CLOCK
        );

        AtomicInteger calls = new AtomicInteger();
        String result = runner.execute("embed", () -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                throw HttpClientErrorException.create(
                        HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests", HttpHeaders.EMPTY,
                        new byte[0], StandardCharsets.UTF_8
                );
            }
            if (n == 2) {
                throw HttpServerErrorException.create(
                        HttpStatus.SERVICE_UNAVAILABLE, "Unavailable", HttpHeaders.EMPTY,
                        new byte[0], StandardCharsets.UTF_8
                );
            }
            if (n == 3) {
                throw new ResourceAccessException("socket timeout");
            }
            if (n == 4) {
                throw new ApiException(ErrorCode.VECTOR_STORE_ERROR, "Pinecone temporarily unavailable");
            }
            return "recovered";
        }, (attempt, delay, err) -> attempts.add(attempt));

        assertThat(result).isEqualTo("recovered");
        assertThat(calls.get()).isEqualTo(5);
        assertThat(attempts).containsExactly(1, 2, 3, 4);
        assertThat(sleeps).containsExactly(100L, 200L, 350L, 350L);
    }

    @Test
    void honorsJitterBoundsAroundExponentialBase() {
        AdaptiveBackoffRunner minJitter = new AdaptiveBackoffRunner(
                3, 1000, 10_000, d -> {}, () -> 0.0, FIXED_CLOCK
        );
        AdaptiveBackoffRunner maxJitter = new AdaptiveBackoffRunner(
                3, 1000, 10_000, d -> {}, () -> 1.0, FIXED_CLOCK
        );

        assertThat(minJitter.computeDelayMs(0, new RuntimeException("429"))).isEqualTo(800L);
        assertThat(maxJitter.computeDelayMs(0, new RuntimeException("429"))).isEqualTo(1200L);
        assertThat(minJitter.computeDelayMs(1, new RuntimeException("429"))).isEqualTo(1600L);
        assertThat(maxJitter.computeDelayMs(1, new RuntimeException("429"))).isEqualTo(2400L);
    }

    @Test
    void honorsRetryAfterDeltaSecondsAndHttpDateClampedToMaxBackoff() {
        List<Long> sleeps = new ArrayList<>();
        AdaptiveBackoffRunner runner = new AdaptiveBackoffRunner(
                3, 100, 5000, sleeps::add, () -> 0.5, FIXED_CLOCK
        );

        HttpHeaders secondsHeaders = new HttpHeaders();
        secondsHeaders.set(HttpHeaders.RETRY_AFTER, "2");
        HttpClientErrorException tooManySeconds = HttpClientErrorException.create(
                HttpStatus.TOO_MANY_REQUESTS, "Rate limit", secondsHeaders,
                new byte[0], StandardCharsets.UTF_8
        );

        HttpHeaders cappedHeaders = new HttpHeaders();
        cappedHeaders.set(HttpHeaders.RETRY_AFTER, "60");
        HttpClientErrorException tooManyCapped = HttpClientErrorException.create(
                HttpStatus.TOO_MANY_REQUESTS, "Rate limit", cappedHeaders,
                new byte[0], StandardCharsets.UTF_8
        );

        String httpDate = DateTimeFormatter.RFC_1123_DATE_TIME
                .withZone(ZoneOffset.UTC)
                .format(FIXED_NOW.plusSeconds(3));
        HttpHeaders dateHeaders = new HttpHeaders();
        dateHeaders.set(HttpHeaders.RETRY_AFTER, httpDate);
        ApiException wrappedDate = new ApiException(
                ErrorCode.VECTOR_STORE_ERROR,
                "Wrapped 429",
                HttpClientErrorException.create(
                        HttpStatus.TOO_MANY_REQUESTS, "Rate limit", dateHeaders,
                        new byte[0], StandardCharsets.UTF_8
                )
        );

        AtomicInteger calls = new AtomicInteger();
        runner.run("upsert", () -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                throw tooManySeconds;
            }
            if (n == 2) {
                throw tooManyCapped;
            }
            if (n == 3) {
                throw wrappedDate;
            }
        }, null);

        assertThat(sleeps).containsExactly(2000L, 5000L, 3000L);
    }

    @Test
    void parseRetryAfterHandlesInvalidAndPastDatesSafely() {
        assertThat(AdaptiveBackoffRunner.parseRetryAfterHeader(null, FIXED_NOW)).isEmpty();
        assertThat(AdaptiveBackoffRunner.parseRetryAfterHeader("   ", FIXED_NOW)).isEmpty();
        assertThat(AdaptiveBackoffRunner.parseRetryAfterHeader("-5", FIXED_NOW)).isEmpty();
        assertThat(AdaptiveBackoffRunner.parseRetryAfterHeader("not-a-date", FIXED_NOW)).isEmpty();

        String pastDate = DateTimeFormatter.RFC_1123_DATE_TIME
                .withZone(ZoneOffset.UTC)
                .format(FIXED_NOW.minusSeconds(10));
        OptionalLong parsedPast = AdaptiveBackoffRunner.parseRetryAfterHeader(pastDate, FIXED_NOW);
        assertThat(parsedPast).hasValue(0L);
    }

    @Test
    void failsFastOnNonRetryableClientErrorsAndValidationExceptions() {
        List<Long> sleeps = new ArrayList<>();
        AdaptiveBackoffRunner runner = new AdaptiveBackoffRunner(
                3, 100, 1000, sleeps::add, () -> 0.5, FIXED_CLOCK
        );

        assertThatThrownBy(() -> runner.run("bad-url", () -> {
            throw new ApiException(ErrorCode.INVALID_REPOSITORY_URL, "bad url");
        }, null)).isInstanceOf(ApiException.class);

        assertThatThrownBy(() -> runner.run("bad-req", () -> {
            throw new ApiException(
                    ErrorCode.VECTOR_STORE_ERROR,
                    "client error",
                    HttpClientErrorException.create(
                            HttpStatus.BAD_REQUEST, "Bad Request", HttpHeaders.EMPTY,
                            new byte[0], StandardCharsets.UTF_8
                    )
            );
        }, null)).isInstanceOf(ApiException.class);

        for (HttpStatus nonRetryable : List.of(
                HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN, HttpStatus.NOT_FOUND
        )) {
            assertThatThrownBy(() -> runner.run("http-" + nonRetryable.value(), () -> {
                throw HttpClientErrorException.create(
                        nonRetryable, nonRetryable.getReasonPhrase(), HttpHeaders.EMPTY,
                        new byte[0], StandardCharsets.UTF_8
                );
            }, null)).isInstanceOf(HttpClientErrorException.class);
        }

        assertThatThrownBy(() -> runner.run("unrelated-number", () -> {
            throw new IllegalStateException("Syntax error at line 502 for entity 1429");
        }, null)).isInstanceOf(IllegalStateException.class);

        assertThat(sleeps).isEmpty();
    }

    @Test
    void stopsAfterMaxRetriesExhausted() {
        List<Long> sleeps = new ArrayList<>();
        AdaptiveBackoffRunner runner = new AdaptiveBackoffRunner(
                2, 50, 500, sleeps::add, () -> 0.5, FIXED_CLOCK
        );

        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> runner.run("exhaust", () -> {
            calls.incrementAndGet();
            throw new ApiException(ErrorCode.GITHUB_RATE_LIMITED, "429");
        }, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.GITHUB_RATE_LIMITED);

        assertThat(calls.get()).isEqualTo(3);
        assertThat(sleeps).containsExactly(50L, 100L);
    }

    @Test
    void preservesInterruptFlagWhenSleepInterrupted() {
        AdaptiveBackoffRunner runner = new AdaptiveBackoffRunner(
                2, 100, 1000,
                ms -> {
                    throw new InterruptedException("stop");
                },
                () -> 0.5,
                FIXED_CLOCK
        );

        try {
            assertThatThrownBy(() -> runner.run("interrupt", () -> {
                throw new ApiException(ErrorCode.GITHUB_RATE_LIMITED, "429");
            }, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("interrupted");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted(); // clear flag for subsequent tests
        }
    }

    @Test
    void extractsJsonRetryDelayFromWrappedApiException() {
        List<Long> sleeps = new ArrayList<>();
        AdaptiveBackoffRunner runner = new AdaptiveBackoffRunner(
                3, 500, 60_000, sleeps::add, () -> 0.5, FIXED_CLOCK
        );

        AtomicInteger calls = new AtomicInteger();
        String result = runner.execute("embed", () -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                throw new ApiException(
                        ErrorCode.UPSTREAM_AI_ERROR,
                        "Embedding call failed",
                        new RuntimeException("429 Too Many Requests. {\"details\":[{\"retryDelay\":\"51s\"}]}")
                );
            }
            if (n == 2) {
                throw new ApiException(
                        ErrorCode.UPSTREAM_AI_ERROR,
                        "Embedding call failed",
                        new RuntimeException("429 Too Many Requests. {\"details\":[{\"retryDelay\":\"6.5s\"}]}")
                );
            }
            return "ok";
        }, null);

        assertThat(result).isEqualTo("ok");
        assertThat(calls.get()).isEqualTo(3);
        assertThat(sleeps).containsExactly(51_000L, 6_500L);
    }

    @Test
    void extractsPleaseRetryInDelayWithCeilingRoundingFromWrappedApiException() {
        List<Long> sleeps = new ArrayList<>();
        AdaptiveBackoffRunner runner = new AdaptiveBackoffRunner(
                3, 500, 60_000, sleeps::add, () -> 0.5, FIXED_CLOCK
        );

        AtomicInteger calls = new AtomicInteger();
        String result = runner.execute("embed", () -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                throw new ApiException(
                        ErrorCode.UPSTREAM_AI_ERROR,
                        "Embedding call failed",
                        new RuntimeException("429 RESOURCE_EXHAUSTED. Please retry in 6.725796676s.")
                );
            }
            if (n == 2) {
                throw new ApiException(
                        ErrorCode.UPSTREAM_AI_ERROR,
                        "Embedding call failed",
                        new RuntimeException("429 RESOURCE_EXHAUSTED. Please retry in 250ms.")
                );
            }
            return "ok";
        }, null);

        assertThat(result).isEqualTo("ok");
        assertThat(calls.get()).isEqualTo(3);
        assertThat(sleeps).containsExactly(6_726L, 250L);
    }

    @Test
    void clampsExtractedGenAiRetryDelayAtMaxBackoffMs() {
        List<Long> sleeps = new ArrayList<>();
        AdaptiveBackoffRunner runner = new AdaptiveBackoffRunner(
                3, 500, 30_000, sleeps::add, () -> 0.5, FIXED_CLOCK
        );

        AtomicInteger calls = new AtomicInteger();
        String result = runner.execute("embed", () -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                throw new ApiException(
                        ErrorCode.UPSTREAM_AI_ERROR,
                        "Embedding call failed",
                        new RuntimeException("429 Too Many Requests. \"retryDelay\":\"51s\"")
                );
            }
            if (n == 2) {
                throw new ApiException(
                        ErrorCode.UPSTREAM_AI_ERROR,
                        "Embedding call failed",
                        new RuntimeException("429 Too Many Requests. Please retry in 51.771034147s.")
                );
            }
            if (n == 3) {
                throw new ApiException(
                        ErrorCode.UPSTREAM_AI_ERROR,
                        "Embedding call failed",
                        new RuntimeException("429 Too Many Requests. \"retryDelay\":\"300s\"")
                );
            }
            return "ok";
        }, null);

        assertThat(result).isEqualTo("ok");
        assertThat(sleeps).containsExactly(30_000L, 30_000L, 30_000L);
    }

    @Test
    void failsFastOnDailyQuotaExhaustionAndExcessiveRetryDelay() {
        List<Long> sleeps = new ArrayList<>();
        AdaptiveBackoffRunner runner = new AdaptiveBackoffRunner(
                5, 500, 30_000, sleeps::add, () -> 0.5, FIXED_CLOCK
        );

        List<RuntimeException> nonRecoverableErrors = List.of(
                new ApiException(
                        ErrorCode.UPSTREAM_AI_ERROR,
                        "Embedding call failed",
                        new RuntimeException(
                                "429 RESOURCE_EXHAUSTED quotaId: EmbedContentRequestsPerDayPerUserPerProjectPerModel-FreeTier"
                        )
                ),
                new ApiException(
                        ErrorCode.TOO_MANY_REQUESTS,
                        "Rate limited",
                        new RuntimeException("429 limit: 1000 requests per day limit exceeded")
                ),
                new ApiException(
                        ErrorCode.UPSTREAM_AI_ERROR,
                        "Embedding call failed",
                        new RuntimeException(
                                "429 RESOURCE_EXHAUSTED. Please retry in 19h50m10.64149496s. \"retryDelay\":\"71410s\""
                        )
                ),
                new ApiException(
                        ErrorCode.UPSTREAM_AI_ERROR,
                        "Embedding call failed",
                        new RuntimeException("429 RESOURCE_EXHAUSTED. \"retryDelay\":\"301s\"")
                ),
                new ApiException(
                        ErrorCode.UPSTREAM_AI_ERROR,
                        "Embedding call failed",
                        new RuntimeException("429 RESOURCE_EXHAUSTED. Please retry in 19h50m10.64149496s.")
                )
        );

        for (RuntimeException error : nonRecoverableErrors) {
            AtomicInteger calls = new AtomicInteger();
            assertThatThrownBy(() -> runner.run("embed", () -> {
                calls.incrementAndGet();
                throw error;
            }, null)).isSameAs(error);
            assertThat(calls.get()).isEqualTo(1);
        }

        assertThat(sleeps).isEmpty();
    }
}
