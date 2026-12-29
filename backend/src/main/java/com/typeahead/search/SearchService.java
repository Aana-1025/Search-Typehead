package com.typeahead.search;

import java.time.Instant;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.typeahead.batch.BatchWriteService;
import com.typeahead.batch.SearchEvent;
import com.typeahead.batch.SearchEventQueue;
import com.typeahead.dataset.DatasetNormalizer;
import com.typeahead.metrics.MetricsCounters;

@Service
public class SearchService {

    private final SearchEventQueue queue;
    private final BatchWriteService writer;
    private final MetricsCounters metrics;

    public SearchService(SearchEventQueue queue, BatchWriteService writer, MetricsCounters metrics) {
        this.queue = queue;
        this.writer = writer;
        this.metrics = metrics;
    }

    public SearchResponse search(SearchRequest request, UUID key) {
        String raw = request == null ? null : request.query();
        if (raw == null || raw.length() > 1024 || raw.indexOf(0) >= 0) {
            throw invalidQuery();
        }
        String normalized = DatasetNormalizer.normalizeQuery(raw);
        // Bound the UTF-8 index key and reject unpaired JSON surrogate escapes.
        if (normalized.isBlank() || normalized.codePointCount(0, normalized.length()) > 256
            || raw.codePoints().anyMatch(c -> c >= 0xD800 && c <= 0xDFFF)) {
            throw invalidQuery();
        }
        SearchEvent event = new SearchEvent(raw.trim(), normalized, Instant.now());
        SearchEventQueue.Outcome outcome = queue.enqueue(event, key);
        if (outcome == SearchEventQueue.Outcome.CONFLICT) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Idempotency key already used for another query");
        }
        metrics.incrementSearchesAccepted();
        if (outcome == SearchEventQueue.Outcome.QUEUED) {
            metrics.incrementSearchesQueued();
            writer.triggerAsyncFlushIfNeeded();
        }
        return new SearchResponse("Searched");
    }

    private ResponseStatusException invalidQuery() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "Expected a nonblank query of up to 256 characters");
    }
}
