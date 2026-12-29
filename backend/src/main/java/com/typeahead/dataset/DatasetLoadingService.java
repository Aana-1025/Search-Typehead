package com.typeahead.dataset;

import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@ConditionalOnProperty(prefix = "app.dataset", name = "load", havingValue = "true")
public class DatasetLoadingService {

    private final DatasetCsvReader datasetCsvReader;
    private final JdbcTemplate jdbcTemplate;

    public DatasetLoadingService(DatasetCsvReader datasetCsvReader, JdbcTemplate jdbcTemplate) {
        this.datasetCsvReader = datasetCsvReader;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public DatasetLoadSummary loadDataset(DatasetProperties properties) throws Exception {
        Instant start = Instant.now();
        Path datasetPath = Path.of(properties.path()).normalize();
        List<CsvQueryRecord> records = datasetCsvReader.read(datasetPath);

        // Seed a fresh database only. Never discard previously acknowledged searches.
        jdbcTemplate.execute("LOCK TABLE pending_search_events, search_queries IN SHARE ROW EXCLUSIVE MODE");
        if (Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
            SELECT EXISTS (SELECT FROM search_queries) OR EXISTS (SELECT FROM pending_search_events)
            """, Boolean.class))) {
            throw new IllegalStateException("Dataset import requires an empty database. Start without app.dataset.load.");
        }
        batchInsertSearchQueries(records, properties.batchSize());
        // Expand prefixes inside PostgreSQL instead of sending millions of inserts over JDBC.
        long prefixesInserted = jdbcTemplate.update("""
            INSERT INTO query_prefixes
                (prefix, query_id, query_text, normalized_query, total_count, trend_score)
            SELECT left(q.normalized_query, n), q.id, q.query_text, q.normalized_query, q.total_count, q.trend_score
            FROM search_queries q
            CROSS JOIN LATERAL generate_series(1, least(char_length(q.normalized_query), ?)) AS lengths(n)
            """, properties.prefixMaxLength());

        return new DatasetLoadSummary(datasetPath, records.size(), records.size(), prefixesInserted,
            properties.prefixMaxLength(), Duration.between(start, Instant.now()));
    }

    private void batchInsertSearchQueries(List<CsvQueryRecord> records, int batchSize) {
        String sql = """
            INSERT INTO search_queries (
                query_text,
                normalized_query,
                total_count,
                trend_score
            ) VALUES (?, ?, ?, ?)
            """;

        for (int start = 0; start < records.size(); start += batchSize) {
            List<CsvQueryRecord> batch = records.subList(start, Math.min(start + batchSize, records.size()));
            jdbcTemplate.batchUpdate(sql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement statement, int index) throws SQLException {
                    CsvQueryRecord record = batch.get(index);
                    statement.setString(1, record.queryText());
                    statement.setString(2, record.normalizedQuery());
                    statement.setLong(3, record.count());
                    statement.setDouble(4, (double) record.count());
                }

                @Override
                public int getBatchSize() {
                    return batch.size();
                }
            });
        }
    }
}
