<div align="center">
  <img src="frontend/src/assets/suggestion-cat-logo.png" alt="" width="88">
  <h1>Search Typeahead</h1>
  <p><strong>Ranked autocomplete, recent trends and searches that survive a restart.</strong></p>
  <p>
    <a href="https://github.com/Aana-1025/Search-Typehead/actions/workflows/verify.yml"><img alt="Build and system tests" src="https://github.com/Aana-1025/Search-Typehead/actions/workflows/verify.yml/badge.svg?branch=main"></a>
    <img alt="Java 21" src="https://img.shields.io/badge/Java-21-f5ccd8?style=flat">
    <img alt="Spring Boot" src="https://img.shields.io/badge/Spring_Boot-ccebd6?style=flat">
    <img alt="PostgreSQL 16" src="https://img.shields.io/badge/PostgreSQL-16-cddffc?style=flat">
    <img alt="Redis 7" src="https://img.shields.io/badge/Redis-7-ffd1cc?style=flat">
    <img alt="React" src="https://img.shields.io/badge/React-dfd6fc?style=flat">
  </p>
  <p>
    <a href="#run-it-locally">Quick start</a> ·
    <a href="#try-it">Walkthrough</a> ·
    <a href="docs/architecture.md">Architecture</a> ·
    <a href="docs/api.md">API</a> ·
    <a href="docs/performance-report.md">Benchmarks</a>
  </p>
</div>

Type **iph** and the app suggests *iphone* and *iphone 15*. Search for a phrase nobody has used before, and it can become a suggestion a few seconds later.

I built this project to explore a question behind that small delay. **What happens if the server stops after it says “Searched” but before it updates the rankings?** The API saves each accepted search in PostgreSQL first. A background worker can pick up unfinished work after a restart.

<p align="center">
  <img src="docs/screenshots/02-iph-suggestions.png" width="880" alt="Pastel search interface showing ranked suggestions for iph with search counts">
</p>

## Try it

1. Type `spring boot`. Use **↑** and **↓** to move between suggestions, **Enter** to search and **Esc** to close the list.
2. Submit a new phrase such as `pink cloud espresso`. The API confirms the submission as soon as the event is durable.
3. Wait for the next batch, normally about five seconds, then type `pink cloud`. The new phrase appears with its count. The trending panel shows recent activity separately from lifetime popularity.

<details>
<summary><strong>See the original search flow in screenshots</strong></summary>

| Home and trending | Multi-word results |
| --- | --- |
| ![Home screen](docs/screenshots/01-home-trending.png) | ![Spring Boot results](docs/screenshots/03-spring-boot-suggestions.png) |

| No match yet | Search accepted | After the batch |
| --- | --- | --- |
| ![Empty result](docs/screenshots/06-fresh-query-no-results.png) | ![Submission confirmation](docs/screenshots/07-fresh-query-search-response.png) | ![New suggestion](docs/screenshots/08-fresh-query-added-suggestion.png) |

</details>

## Under the hood

```mermaid
flowchart TD
    UI["React search box"] -->|GET /suggest| Read["Normalize prefix"]
    Read --> Cache{"Redis hit?"}
    Cache -->|Yes| Results["Up to 10 suggestions"]
    Cache -->|No| Index["PostgreSQL prefix index"]
    Index --> Results
    UI -->|POST /search| Inbox["Durable search queue"]
    Inbox --> Batch["Group by query and UTC hour"]
    Batch --> Index
    Batch --> Trends["Hourly activity"]
    Batch -->|After commit| Evict["Evict affected cache keys"]
```

| Engineering question | Implementation |
| --- | --- |
| How do retries avoid double counting? | An optional UUID in `Idempotency-Key` deduplicates matching retries for 24 hours, even after a flush. |
| What if the worker fails halfway through? | The [writer](backend/src/main/java/com/typeahead/batch/BatchWriteService.java) commits counts, prefixes, hourly activity, audit and queue removal together. A rollback restores the pending events. |
| What happens to a long query? | PostgreSQL indexes the first 50 Unicode code points. Longer prefixes use a literal filter and bypass Redis. |
| What if Redis is unavailable? | The API reads PostgreSQL. The three cache owners are logical partitions on one Redis instance. |

[Read the transaction walkthrough](docs/architecture.md) · [Explore the limits](docs/design-tradeoffs.md)

## Measurements

[GitHub Actions run #4](https://github.com/Aana-1025/Search-Typehead/actions/runs/52603406144) loaded **100,000 synthetic queries** and **4,369,342 prefix rows**. The benchmark used 16 HTTP clients on the same runner as the API.

| GET /suggest | Requests | Cache hits | Requests/s | p50 | p95 | p99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| First pass | 1,000 | 0 | 524.9 | 19.79 ms | 42.24 ms | 527.82 ms |
| Repeated prefixes | 10,000 | 10,000 | 2232.6 | 6.39 ms | 12.97 ms | 17.9 ms |

The second pass reuses the same 1,000 prefixes ten times. These are local read measurements on synthetic data. The first pass includes JVM warm-up.

[Method, environment and raw numbers](docs/performance-report.md) · [System test](scripts/verify_system.py) · [Read benchmark](scripts/benchmark.py)

## Run it locally

Install **JDK 21**, **Docker Compose v2** and **Node.js 22** with npm. The Maven wrapper and the 100,000-query synthetic CSV are included. Python 3.10+ is optional for the benchmark.

### 1. Start PostgreSQL and Redis

```sh
git clone https://github.com/Aana-1025/Search-Typehead.git
cd Search-Typehead
docker compose up -d --wait
```

### 2. Start the API and import the dataset once

From the repository root in PowerShell:

```powershell
cd backend
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--app.dataset.load=true --app.dataset.path=../data/queries.csv"
```

On macOS or Linux:

```sh
cd backend
sh mvnw spring-boot:run "-Dspring-boot.run.arguments=--app.dataset.load=true --app.dataset.path=../data/queries.csv"
```

Wait for **Total time taken** in the backend log. Populating millions of prefix rows can take several minutes. Import requires an empty database and refuses to overwrite existing searches.

**On subsequent starts**, run `.\mvnw.cmd spring-boot:run` on Windows or `sh mvnw spring-boot:run` on macOS/Linux from `backend/`. Omit the import flags.

### 3. Start the UI

In another terminal from the repository root:

```sh
cd frontend
npm ci
npm run dev
```

Open [the search page](http://localhost:5173) or [try the API directly](http://localhost:8082/suggest?q=iph). To stop, press Ctrl+C in both terminals and run `docker compose down` at the root. The named database volume persists.

## Explore the API

| Request | What to look for |
| --- | --- |
| `GET /suggest?q=iph` | Repeat the request and check whether the source changes from `postgres` to `cache`. |
| `POST /search` | Send `{"query":"pink cloud espresso"}`. A matching retry with the same key returns the same response. |
| `GET /batch/debug` and `POST /batch/flush` | Inspect the backlog or process one batch immediately. |
| `GET /trending?window=24h&limit=5` | Compare recent activity with lifetime counts. |
| `GET /metrics/summary` | Inspect cache hits, PostgreSQL reads, grouped updates and row counts. |

[All endpoints and response examples](docs/api.md)

## Verify your changes

| Directory | Command |
| --- | --- |
| `backend/` | `.\mvnw.cmd verify` in PowerShell or `sh mvnw verify` on macOS/Linux |
| `frontend/` | `npm ci` followed by `npm run build` |
| Repository root, with the seeded API running | `python scripts/benchmark.py --clients 16 --prefixes 1000 --repeats 10` |

[GitHub Actions](.github/workflows/verify.yml) also uses disposable PostgreSQL and Redis services for the full system checks. The test deliberately kills its own JVM and forces a database rollback. Keep it separate from any database you care about.

This is a local engineering project. Before exposing the API publicly, restrict the debug and flush endpoints and review the [deployment boundaries](docs/design-tradeoffs.md#deployment-boundary).

---

<div align="center">
  <img src="frontend/src/assets/footer-heart.png" width="24" alt="">
  <br>
  Built by <a href="https://github.com/Aana-1025">Antara Sanjay Utane</a>
</div>
