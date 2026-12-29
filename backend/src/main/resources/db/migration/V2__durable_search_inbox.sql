CREATE TABLE pending_search_events (
    id BIGSERIAL PRIMARY KEY,
    query_text TEXT NOT NULL,
    normalized_query TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

-- Retain retry keys independently of the short-lived pending rows.
CREATE TABLE search_receipts (
    request_id UUID PRIMARY KEY,
    normalized_query TEXT NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX search_receipts_expiry ON search_receipts (received_at);

-- Each batch refreshes the prefix rows belonging to a query. The existing
-- (prefix, query_id) index cannot efficiently find them by query_id alone.
CREATE INDEX idx_query_prefixes_query_id ON query_prefixes (query_id);
