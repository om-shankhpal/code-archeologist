package com.codearcheologist.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Configures the bounded in-process executor for asynchronous repository ingestion jobs.
 *
 * <p>Uses {@link ThreadPoolExecutor.AbortPolicy} so saturated queues fail fast with a
 * {@code RejectedExecutionException} instead of blocking servlet request threads.</p>
 */
@Configuration
public class AsyncIngestionConfig {

    public static final String INGESTION_EXECUTOR_BEAN = "ingestionTaskExecutor";

    @Bean(name = INGESTION_EXECUTOR_BEAN)
    public Executor ingestionTaskExecutor(
            @Value("${ingestion.max-concurrent-jobs:2}") int maxConcurrentJobs,
            @Value("${ingestion.queue-capacity:100}") int queueCapacity
    ) {
        if (maxConcurrentJobs < 1) {
            throw new IllegalArgumentException("ingestion.max-concurrent-jobs must be >= 1.");
        }
        if (queueCapacity < 1) {
            throw new IllegalArgumentException("ingestion.queue-capacity must be >= 1.");
        }

        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(maxConcurrentJobs);
        executor.setMaxPoolSize(maxConcurrentJobs);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix("ingestion-worker-");
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAwaitTerminationSeconds(10);
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }
}
