package com.jobbeacon.llm;

import com.jobbeacon.repository.ChatTurnLogRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Stores {@link ChatTurnLog}s off the chat thread, so a slow or failing database never delays or breaks a turn.
 * Turns arriving while {@code app.chat.log.max-pending} writes are queued are dropped.
 */
@Slf4j
@Component
public class ChatTurnRecorder implements AutoCloseable {

    private static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(5);

    private final ChatTurnLogRepository repository;
    private final boolean enabled;
    private final Duration retention;
    private final Semaphore pending;
    private final ExecutorService executor =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("chat-log-", 0).factory());

    public ChatTurnRecorder(
            ChatTurnLogRepository repository,
            @Value("${app.chat.log.enabled:true}") boolean enabled,
            @Value("${app.chat.log.retention:180d}") Duration retention,
            @Value("${app.chat.log.max-pending:200}") int maxPending
    ) {
        this.repository = repository;
        this.enabled = enabled;
        this.retention = retention;
        this.pending = new Semaphore(Math.max(1, maxPending));
    }

    public void record(ChatTurnLog turn) {
        if (!enabled) {
            return;
        }
        if (!pending.tryAcquire()) {
            log.warn("(record) Too many chat logs waiting, dropped: turnId={}", turn.id());
            return;
        }
        try {
            executor.submit(() -> save(turn));
        } catch (RejectedExecutionException exception) {
            pending.release();
            log.warn("(record) Chat log executor rejected the turn: turnId={}", turn.id());
        }
    }

    private void save(ChatTurnLog turn) {
        try {
            repository.save(turn);
        } catch (RuntimeException exception) {
            log.warn("(save) Could not store chat log: turnId={}, error={}",
                    turn.id(), exception.getClass().getSimpleName(), exception);
        } finally {
            pending.release();
        }
    }

    /** Deletes logs older than {@code app.chat.log.retention}, every night at 03:30 (Vietnam time). */
    @Scheduled(cron = "${app.chat.log.cleanup-cron:0 30 3 * * *}", zone = "Asia/Ho_Chi_Minh")
    public void deleteExpired() {
        if (!enabled || retention.isZero() || retention.isNegative()) {
            return;
        }
        try {
            int deleted = repository.deleteOlderThan(Instant.now().minus(retention));
            log.info("(deleteExpired) Deleted {} chat logs older than {}", deleted, retention);
        } catch (RuntimeException exception) {
            log.warn("(deleteExpired) Could not delete old chat logs", exception);
        }
    }

    @Override
    public void close() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException exception) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "app.chat.log.enabled", havingValue = "true", matchIfMissing = true)
    static class Scheduling {
    }
}
