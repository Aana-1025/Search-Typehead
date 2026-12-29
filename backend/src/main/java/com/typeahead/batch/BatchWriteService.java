package com.typeahead.batch;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.typeahead.cache.CacheInvalidationService;
import com.typeahead.dataset.DatasetProperties;
import com.typeahead.search.StoredSearchQuery;

@Service
public class BatchWriteService {

    private static final Logger LOGGER = LoggerFactory.getLogger(BatchWriteService.class);
    private static final String BUCKET_GRANULARITY = "HOUR";

    private final BatchWriteProperties batchWriteProperties;
    private final DatasetProperties datasetProperties;
    private final SearchEventQueue searchEventQueue;
    private final BatchWriteRepository batchWriteRepository;
    private final BatchFlushAuditRepository batchFlushAuditRepository;
    private final CacheInvalidationService cacheInvalidationService;
    private final TransactionTemplate transactionTemplate;
    private final AtomicInteger arrivals = new AtomicInteger();
    private final AtomicBoolean flushInProgress = new AtomicBoolean(false);
    private final ExecutorService flushExecutor = Executors.newSingleThreadExecutor();

    public BatchWriteService(
        BatchWriteProperties batchWriteProperties,
        DatasetProperties datasetProperties,
        SearchEventQueue searchEventQueue,
        BatchWriteRepository batchWriteRepository,
        BatchFlushAuditRepository batchFlushAuditRepository,
        CacheInvalidationService cacheInvalidationService,
        TransactionTemplate transactionTemplate
    ) {
        this.batchWriteProperties = batchWriteProperties;
        this.datasetProperties = datasetProperties;
        this.searchEventQueue = searchEventQueue;
        this.batchWriteRepository = batchWriteRepository;
        this.batchFlushAuditRepository = batchFlushAuditRepository;
        this.cacheInvalidationService = cacheInvalidationService;
        this.transactionTemplate = transactionTemplate;
    }

    public BatchDebugResponse debug() {
        return new BatchDebugResponse(
            batchWriteProperties.enabled(),
            searchEventQueue.size(),
            batchWriteProperties.flushIntervalMs(),
            batchWriteProperties.maxEvents()
        );
    }

    public void triggerAsyncFlushIfNeeded() {
        if (!batchWriteProperties.enabled() || arrivals.incrementAndGet() < batchWriteProperties.maxEvents()) {
            return;
        }

        if (flushInProgress.compareAndSet(false, true)) {
            try {
                flushExecutor.execute(this::flushWithLockHeld);
            } catch (RejectedExecutionException stopping) {
                flushInProgress.set(false);
                LOGGER.warn("Writer stopping, pending events will be picked up on restart");
            }
        }
    }

    @Scheduled(fixedDelayString = "${app.batch.flush-interval-ms:5000}",
        initialDelayString = "${app.batch.flush-interval-ms:5000}")
    public void scheduledFlush() {
        if (!batchWriteProperties.enabled()) {
            return;
        }

        if (flushInProgress.compareAndSet(false, true)) {
            flushWithLockHeld();
        }
    }

    public BatchFlushResult flushNow() {
        if (!batchWriteProperties.enabled()) {
            Instant now = Instant.now();
            return new BatchFlushResult(UUID.randomUUID(), 0, 0, 0, now, now, BatchFlushStatus.SKIPPED_EMPTY);
        }

        if (!flushInProgress.compareAndSet(false, true)) {
            Instant now = Instant.now();
            return new BatchFlushResult(UUID.randomUUID(), 0, 0, 0, now, now, BatchFlushStatus.SKIPPED_BUSY);
        }

        return flushWithLockHeld();
    }

    @PreDestroy
    void shutdownExecutor() {
        flushExecutor.shutdown();
    }

    private BatchFlushResult flushWithLockHeld() {
        try {
            // A local scheduling hint only. PostgreSQL owns the actual backlog.
            arrivals.set(0);
            return drainAggregateWriteAndAudit();
        } finally {
            flushInProgress.set(false);
        }
    }

    private BatchFlushResult drainAggregateWriteAndAudit() {
        Instant startedAt = Instant.now();
        UUID batchId = UUID.randomUUID();
        AtomicInteger eventCount = new AtomicInteger();
        // All workers acquire query row locks in the same order.
        Map<String, AggregatedSearchUpdate> updates = new TreeMap<>();
        BatchFlushResult result;
        try {
            result = transactionTemplate.execute(status -> {
                List<SearchEvent> events = searchEventQueue.drain(batchWriteProperties.maxDrainEvents());
                eventCount.set(events.size());
                if (events.isEmpty()) {
                    return new BatchFlushResult(batchId, 0, 0, 0, startedAt, Instant.now(),
                        BatchFlushStatus.SKIPPED_EMPTY);
                }
                for (SearchEvent event : events) {
                    updates.computeIfAbsent(event.normalizedQuery(), ignored -> new AggregatedSearchUpdate())
                        .add(event);
                }
                updates.forEach(this::writeQuery);
                BatchFlushResult success = new BatchFlushResult(batchId, events.size(), updates.size(),
                    updates.size(), startedAt, Instant.now(), BatchFlushStatus.SUCCESS);
                batchFlushAuditRepository.insertAudit(success);
                return success;
            });
        } catch (RuntimeException failure) {
            // The rolled-back DELETE makes events available again. Never enqueue a second copy.
            BatchFlushResult failed = new BatchFlushResult(batchId, eventCount.get(), updates.size(),
                0, startedAt, Instant.now(), BatchFlushStatus.FAILED);
            try {
                batchFlushAuditRepository.insertAudit(failed);
            } catch (RuntimeException auditFailure) {
                failure.addSuppressed(auditFailure);
            }
            logFailure(failed, failure);
            throw failure;
        }
        if (result == null) {
            throw new IllegalStateException("Batch transaction returned no result");
        }
        if (result.status() == BatchFlushStatus.SUCCESS) {
            invalidateCaches(updates.keySet());
            logResult(result);
        }
        return result;
    }

    private void writeQuery(String normalizedQuery, AggregatedSearchUpdate update) {
        StoredSearchQuery query = batchWriteRepository.upsertQuery(
            update.queryText, normalizedQuery, update.count);
        batchWriteRepository.replacePrefixes(query, datasetProperties.prefixMaxLength());
        update.hourlyCounts.forEach((hour, delta) ->
            batchWriteRepository.upsertActivityBucket(query.id(), hour, BUCKET_GRANULARITY, delta));
    }

    private void invalidateCaches(Iterable<String> normalizedQueries) {
        for (String normalizedQuery : normalizedQueries) {
            try {
                cacheInvalidationService.invalidateQueryPrefixes(normalizedQuery, datasetProperties.prefixMaxLength());
            } catch (RuntimeException exception) {
                LOGGER.warn("Batch committed but Redis eviction failed", exception);
            }
        }
    }

    private void logResult(BatchFlushResult result) {
        long durationMs = ChronoUnit.MILLIS.between(result.startedAt(), result.finishedAt());
        LOGGER.info(
            "BATCH_FLUSH batchId={} rawEvents={} uniqueQueries={} dbWrites={} durationMs={} status={}",
            result.batchId(),
            result.rawEventCount(),
            result.uniqueQueryCount(),
            result.dbWriteCount(),
            durationMs,
            result.status()
        );
    }

    private void logFailure(BatchFlushResult result, RuntimeException exception) {
        long durationMs = ChronoUnit.MILLIS.between(result.startedAt(), result.finishedAt());
        LOGGER.warn(
            "BATCH_FLUSH batchId={} rawEvents={} uniqueQueries={} dbWrites={} durationMs={} status={}",
            result.batchId(),
            result.rawEventCount(),
            result.uniqueQueryCount(),
            result.dbWriteCount(),
            durationMs,
            result.status(),
            exception
        );
    }

    private static final class AggregatedSearchUpdate {
        private final Map<LocalDateTime, Long> hourlyCounts = new TreeMap<>();
        private String queryText;
        private long count;

        void add(SearchEvent event) {
            queryText = event.queryText();
            count++;
            LocalDateTime hour = LocalDateTime.ofInstant(event.createdAt(), ZoneOffset.UTC)
                .truncatedTo(ChronoUnit.HOURS);
            hourlyCounts.merge(hour, 1L, Long::sum);
        }
    }
}
