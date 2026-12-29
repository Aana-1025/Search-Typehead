# How a search moves through the system

[Back to the project](../README.md) · [API examples](api.md) · [Design choices](design-tradeoffs.md)

## Reading suggestions

The React client waits 300 ms after a change. A request number prevents an older response from replacing the latest suggestions. A separate input version guards the delayed refresh after a submission.

1. [SuggestionService](../backend/src/main/java/com/typeahead/suggest/SuggestionService.java) trims the input, collapses whitespace and lowercases it using the root locale. Empty input returns no suggestions.
2. [SuggestionCacheService](../backend/src/main/java/com/typeahead/cache/SuggestionCacheService.java) routes a key to a logical owner on a consistent hash ring. All three logical owners use the same Redis server. A cached empty list is a hit too.
3. On a miss, PostgreSQL looks up the first 50 Unicode code points or the whole prefix if shorter. A literal `starts_with` test disambiguates longer input. Results are ordered by total count descending, then display text and ID ascending. The limit is ten.
4. The API caches indexed prefixes for 300 seconds. Longer prefixes bypass Redis so the writer never needs to find cached keys beyond the prefix index. Failures reading or populating Redis fall back to the database result.

## Accepting and processing searches

```mermaid
sequenceDiagram
    participant Client
    participant API
    participant PG as PostgreSQL
    participant Worker as Batch writer
    participant Cache as Redis
    Client->>API: POST /search
    API->>PG: Claim optional key and insert pending event
    PG-->>API: Commit
    API-->>Client: 200 Searched
    Worker->>PG: Claim unlocked events in ID order
    Worker->>PG: Update counts, prefixes, hourly activity and audit
    alt Successful transaction
        PG-->>Worker: Commit including removal of pending rows
        Worker->>Cache: Evict affected prefixes
    else Failed transaction
        PG-->>Worker: Roll back including pending rows
        Worker->>PG: Attempt separate failure audit
    end
```

[SearchEventQueue](../backend/src/main/java/com/typeahead/batch/SearchEventQueue.java) commits one pending event per new request. A caller can supply a UUID to deduplicate retries for 24 hours. The receipt and event commit together. A replay with the same normalized text returns the original response without adding another event. A different query with that key gets HTTP 409. Unkeyed requests count independently. Expired receipts are reusable immediately and a scheduled task removes up to 10,000 expired rows per minute.

[BatchWriteService](../backend/src/main/java/com/typeahead/batch/BatchWriteService.java) runs on a five-second fixed delay by default. Every 500 new arrivals on a JVM can also trigger an early flush. This counter is a scheduling hint. The database holds the backlog, which survives a restart.

Each flush claims up to 5,000 rows using `FOR UPDATE SKIP LOCKED`. A transaction deletes the claimed rows, aggregates repeated queries and updates the results. Concurrent writers can claim disjoint rows and acquire query locks in sorted order. A JVM crash before commit releases the claims on disconnection. After commit there are no pending copies to replay. The database still owns durability, so keep the PostgreSQL volume.

## Counts, time and visibility

- A batch performs one total-count upsert per distinct normalized query. It regenerates the query's prefixes and increments one activity bucket per UTC event hour. Delayed processing preserves the event hour.
- Trending uses hourly buckets. The cutoff excludes a partially overlapping oldest bucket when its start precedes the cutoff. The result approximates a rolling window.
- The success audit commits with the data. A failed transaction can record a separate failure audit if PostgreSQL is reachable.
- Redis eviction starts after commit. A reader racing an eviction or a failed eviction can return an older value until expiry. A successful submission guarantees persistence of the event, not immediate visibility in the rankings.
- The metrics endpoint combines process counters and database history. A restart resets request counters. The audit totals persist.

## Schema and startup

[Flyway V1](../backend/src/main/resources/db/migration/V1__create_core_schema.sql) defines the query, prefix, activity and audit tables. Its Kafka offsets table is unused. [V2](../backend/src/main/resources/db/migration/V2__durable_search_inbox.sql) adds the pending queue, retry receipts and an index for refreshing one query's prefix rows.

Dataset import is opt-in and requires an empty query table and pending queue. PostgreSQL expands the CSV into prefix rows with `generate_series` in the import transaction. Wait for the import to finish before serving traffic. Use the same prefix limit for imports and live writes.
