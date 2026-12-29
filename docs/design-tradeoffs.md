# Design choices and limits

[Back to the project](../README.md) · [Architecture](architecture.md) · [Measurements](performance-report.md)

| Choice | Benefit | Cost or limitation |
| --- | --- | --- |
| Materialized prefixes | A ranked lookup starts with an equality condition on the prefix. | Each query takes up to 50 prefix rows, all refreshed when its count changes. |
| PostgreSQL inbox | Acknowledged events survive a JVM restart. Rollback makes a claimed event available again. | Each search needs a database commit even when several events share one ranking update. |
| Optional UUID receipts | HTTP retries can reuse a key even after the worker has flushed. | The client must resend that key. It expires after 24 hours and is global to this demo. |
| Hourly buckets | Delayed events retain their original UTC hour. | Results approximate rolling windows. The oldest partial hour can be missed. |
| Cache aside | Repeated prefixes avoid database lookups. Redis failures still allow PostgreSQL reads. | A miss concurrent with an eviction can put back stale data for the remaining cache lifetime. |
| Logical hash ring | The debug endpoint shows deterministic routing. | One physical Redis instance provides no replica failover. |

## What to measure before scaling

1. Compare the current prefix table with a smaller index on a realistic mix of short and long prefixes. Capture query plans, on-disk bytes and p99 latency.
2. Measure new events per second against completed events per second. With sustained overload, pending rows accumulate in PostgreSQL. Track backlog age and provision storage or apply backpressure.
3. Run the workload from a different machine with a representative network, search distribution and write rate. The included benchmark targets local HTTP reads.
4. Test multiple application replicas under contention. Skipping locked rows can change global processing order, so the display spelling can reflect the last batch to commit.

## Deployment boundary

This is a local demonstration with synthetic queries. Compose binds the services to loopback. The API includes unauthenticated debug, metrics and manual flush routes. Before any public deployment, restrict those routes, replace development credentials, define retention for query text and audit records, and establish capacity limits and recovery monitoring.
