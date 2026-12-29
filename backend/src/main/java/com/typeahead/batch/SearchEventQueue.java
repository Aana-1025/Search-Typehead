package com.typeahead.batch;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class SearchEventQueue {

    public enum Outcome { QUEUED, REPLAY, CONFLICT }

    private final JdbcTemplate jdbc;

    public SearchEventQueue(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public Outcome enqueue(SearchEvent event, UUID key) {
        if (key != null) {
            int claimed = jdbc.update("""
                INSERT INTO search_receipts (request_id, normalized_query) VALUES (?, ?)
                ON CONFLICT (request_id) DO UPDATE
                SET normalized_query = EXCLUDED.normalized_query, received_at = now()
                WHERE search_receipts.received_at <= now() - interval '24 hours'
                """, key, event.normalizedQuery());
            if (claimed == 0) {
                // ON CONFLICT locked this unexpired receipt until commit.
                String original = jdbc.queryForObject(
                    "SELECT normalized_query FROM search_receipts WHERE request_id = ?", String.class, key);
                return event.normalizedQuery().equals(original) ? Outcome.REPLAY : Outcome.CONFLICT;
            }
        }
        jdbc.update("""
            INSERT INTO pending_search_events (query_text, normalized_query, created_at)
            VALUES (?, ?, ?)
            """, event.queryText(), event.normalizedQuery(), Timestamp.from(event.createdAt()));
        return Outcome.QUEUED;
    }

    // A rollback restores every claimed row, including on process death.
    @Transactional(propagation = Propagation.MANDATORY)
    public List<SearchEvent> drain(int limit) {
        return jdbc.query("""
            WITH claimed AS (
                SELECT id FROM pending_search_events
                ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED
            ), removed AS (
                DELETE FROM pending_search_events e USING claimed
                WHERE e.id = claimed.id
                RETURNING e.id, e.query_text, e.normalized_query, e.created_at
            )
            SELECT query_text, normalized_query, created_at FROM removed ORDER BY id
            """, (rs, row) -> new SearchEvent(
                rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant()), limit);
    }

    @Scheduled(fixedDelay = 60000, initialDelay = 60000)
    public void expireReceipts() {
        jdbc.update("""
            DELETE FROM search_receipts WHERE request_id IN (
                SELECT request_id FROM search_receipts
                WHERE received_at <= now() - interval '24 hours'
                ORDER BY received_at LIMIT 10000 FOR UPDATE SKIP LOCKED
            )
            """);
    }

    public int size() {
        return jdbc.queryForObject("SELECT count(*) FROM pending_search_events", Integer.class);
    }
}
