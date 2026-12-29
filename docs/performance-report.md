# Measuring autocomplete

[Back to the project](../README.md) · [Benchmark source](../scripts/benchmark.py) · [System check](../scripts/verify_system.py)

## Recorded run

[GitHub Actions run #4](https://github.com/Aana-1025/Search-Typehead/actions/runs/52603406144) loaded **100,000 synthetic queries** and **4,369,342 prefix rows**. The benchmark used 16 HTTP clients on the same runner as the API.

[Raw measurements](proof/benchmark.json) · [Tested revision](https://github.com/Aana-1025/Search-Typehead/commit/11111fd25c971c246048a2e3cb30ad1de1ad95c1)

| GET /suggest | Requests | Cache hits | Requests/s | p50 | p95 | p99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| First pass | 1,000 | 0 | 524.9 | 19.79 ms | 42.24 ms | 527.82 ms |
| Repeated prefixes | 10,000 | 10,000 | 2232.6 | 6.39 ms | 12.97 ms | 17.9 ms |

These are measurements of `GET /suggest` over loopback. The API, load generator, PostgreSQL 16 and Redis 7 ran on the same GitHub-hosted Ubuntu runner with Java 21. The data came from the repository's synthetic CSV. No production traffic or external network hop was involved.

## Reproduce the read test

Load the dataset once using the [quick start](../README.md#run-it-locally). With the API running, use Python 3.10 or newer from the repository root.

```sh
python scripts/benchmark.py --clients 16 --prefixes 1000 --repeats 10
```

The script does not clear Redis or change search counts. Use a fresh isolated Redis instance to reproduce a first pass with no hits. Rerunning against a warmed instance will change the first pass.

1. Read the CSV in file order. Choose distinct prefixes of varying lengths, always taken from actual queries.
2. Use 16 clients, each with its own persistent HTTP connection. Each client sends its next request after the previous response. No fixed target request rate is imposed.
3. Visit each of the 1,000 prefixes once. Then repeat that same set ten times. Report the number of responses marked `cache` in each pass.
4. Validate every result, including literal prefix, nonempty result set, ten-item cap and descending count. A failed request or validation error stops the run.
5. Measure elapsed time from sending a request to receiving the complete body. Compute nearest-rank p50, p95 and p99. Throughput uses the whole pass including client setup and response validation.

The first pass includes initial connection costs and JVM warm-up. The second pass intentionally repeats the same keys. These two passes cannot isolate Redis speedup or predict latency under an arbitrary mix of reads and writes.

## Failure checks

The [workflow](../.github/workflows/verify.yml) provisions empty disposable services for each job. Its system check uses a long flush interval so that the test controls when each batch runs.

- Submit 24 requests across eight client threads with one UUID. Verify one pending event and HTTP 409 for a conflicting query.
- Kill the JVM before flushing, start a new instance and retry the same request. Verify that one pending event remains.
- Move the first event back three hours and submit a new occurrence. Force the success audit to fail through a temporary database constraint. Verify that neither counts nor activity escaped the rollback.
- Remove the constraint and retry. Check one grouped query update, two distinct UTC buckets, the correct one-hour and 24-hour totals, cache eviction and a replay after commit.
- Exercise two queries with a shared 50-code-point prefix ending in an emoji. Confirm that longer inputs select the correct result. Expire a receipt and verify that the key can be reused.

## Reading older metrics

The original [application counters](proof/metrics-summary.json) and [batch example](proof/batch-flush-success.json) predate the durable queue. They remain as historical examples. The 73 events and 44 grouped updates in those counters describe logical query updates. Physical writes also include prefix rows, activity buckets, audit data and, in the current implementation, pending events and optional receipts.
