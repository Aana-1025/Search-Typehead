package com.typeahead.suggest;

import java.util.List;

import com.typeahead.dataset.DatasetProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class PostgresSuggestionRepository implements SuggestionRepository {

    private final JdbcTemplate jdbcTemplate;

    private final int indexedLength;

    public PostgresSuggestionRepository(JdbcTemplate jdbcTemplate, DatasetProperties dataset) {
        this.indexedLength = dataset.prefixMaxLength();
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public List<SuggestionItem> findSuggestions(String normalizedPrefix, int limit) {
        return jdbcTemplate.query(
            """
            SELECT query_text, total_count
            FROM query_prefixes
            WHERE prefix = left(?, ?) AND starts_with(normalized_query, ?)
            ORDER BY total_count DESC, query_text ASC, query_id ASC
            LIMIT ?
            """,
            (resultSet, rowNum) -> new SuggestionItem(
                resultSet.getString("query_text"),
                resultSet.getLong("total_count")
            ),
            normalizedPrefix, indexedLength, normalizedPrefix,
            limit
        );
    }
}
