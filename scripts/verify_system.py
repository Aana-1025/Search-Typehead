"""End-to-end checks only for the disposable service containers in GitHub Actions."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import json
import os
from pathlib import Path
import subprocess
import sys
import time
from urllib.error import HTTPError
from urllib.parse import quote
from urllib.request import Request, urlopen
from uuid import uuid4

ROOT = Path(__file__).resolve().parents[1]
BASE = "http://127.0.0.1:8082"


def sql(statement):
    return subprocess.check_output(
        ["psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-p", "55432",
         "-U", "typeahead", "-d", "typeahead", "-c", statement],
        env={**os.environ, "PGPASSWORD": "typeahead"}, text=True, timeout=15).strip()


def call(path, query=None, key=None, expected=200):
    headers = {"Content-Type": "application/json"}
    if key:
        headers["Idempotency-Key"] = key
    data = json.dumps({"query": query}).encode() if query is not None else None
    method = "POST" if data or path == "/batch/flush" else "GET"
    request = Request(BASE + path, data, headers, method=method)
    try:
        with urlopen(request, timeout=15) as response:
            assert response.status == expected, (path, response.status, expected)
            return json.load(response)
    except HTTPError as error:
        if expected != error.code:
            raise
        error.close()


@contextmanager
def server(seed=False):
    jar, = (ROOT / "backend/target").glob("*.jar")
    args = ["java", "-Duser.timezone=UTC", "-jar", str(jar), "--app.batch.flush-interval-ms=3600000"]
    if seed:
        args += ["--app.dataset.load=true", "--app.dataset.path=data/queries.csv"]
    with open("system-test.log", "w") as log:
        proc = subprocess.Popen(args, stdout=log, stderr=subprocess.STDOUT, cwd=ROOT)
        try:
            deadline = time.monotonic() + 420
            marker = "Total time taken:" if seed else "Started TypeaheadApplication"
            while marker not in Path(log.name).read_text():
                if proc.poll() is not None or time.monotonic() > deadline:
                    raise RuntimeError("Application did not start or finish seeding")
                time.sleep(1)
            assert call("/health")["status"] == "UP"
            yield
        except BaseException:
            print(Path(log.name).read_text()[-5000:])
            raise
        finally:
            proc.kill()
            proc.wait(timeout=15)


def verify():
    if os.environ.get("GITHUB_ACTIONS") != "true" or not __debug__:
        raise SystemExit("Run only in CI with disposable containers and Python assertions enabled")
    query = "kitten 🐾"
    prefix_path = "/suggest?q=" + quote(query)
    key = str(uuid4())
    with server(seed=True):
        db = call("/metrics/summary")["database"]
        print("SEEDED", db, flush=True)
        assert db["searchQueries"] == 100000 and db["queryPrefixes"] > 1000000
        subprocess.run([sys.executable, "scripts/benchmark.py"], check=True)
        assert call(prefix_path)["count"] == 0
        assert call(prefix_path)["source"] == "cache"
        call("/search", " ", expected=400)
        call("/search", "a" * 257, expected=400)
        call("/search", "a\x00b", expected=400)
        call("/search", query, "invalid", expected=400)
        with ThreadPoolExecutor(max_workers=8) as pool:
            replies = list(pool.map(lambda _: call("/search", query, key), range(24)))
        assert replies == [{"message": "Searched"}] * 24
        call("/search", "different", key, expected=409)
        assert call("/batch/debug")["queueSize"] == 1
        print("PASS: 24 submissions across 8 clients with one key queued one event", flush=True)
    # The first JVM was killed without a graceful shutdown or a flush.
    with server():
        assert call("/batch/debug")["queueSize"] == 1
        call("/search", "  KITTEN  🐾 ", key)
        assert call("/batch/debug")["queueSize"] == 1
        sql("UPDATE pending_search_events SET created_at = now() - interval '3 hours'")
        call("/search", query)
        # Reject the audit insert after the other writes have already run.
        sql("ALTER TABLE batch_flush_audit ADD CONSTRAINT fail_success CHECK (status <> 'SUCCESS')")
        try:
            call("/batch/flush", expected=500)
            assert call("/batch/debug")["queueSize"] == 2
            assert sql("SELECT count(*) FROM search_queries") == "100000"
            assert sql("SELECT count(*) FROM query_activity_buckets") == "0"
            assert sql("SELECT status FROM batch_flush_audit") == "FAILED"
        finally:
            sql("ALTER TABLE batch_flush_audit DROP CONSTRAINT fail_success")
        result = call("/batch/flush")
        assert result == dict(status="SUCCESS", rawEventCount=2, uniqueQueryCount=1, dbWriteCount=1), result
        assert call("/batch/debug")["queueSize"] == 0
        assert call(prefix_path)["suggestions"] == [{"query": query, "count": 2}]
        assert call(prefix_path)["source"] == "cache"
        assert sql("SELECT count(*) FROM query_activity_buckets") == "2"
        assert call("/trending?window=1h")["items"][0]["recentCount"] == 1
        assert call("/trending?window=24h")["items"][0]["recentCount"] == 2
        call("/search", query, key)
        assert call("/batch/flush")["status"] == "SKIPPED_EMPTY"
        # Queries sharing their indexed prefix must remain distinct beyond it.
        common = "z" * 49 + "🐾"
        for suffix in ("a", "b"):
            call("/search", common + suffix)
        assert call("/batch/flush")["uniqueQueryCount"] == 2
        assert call("/suggest?q=" + quote(common))["count"] == 2
        long_prefix = "/suggest?q=" + quote(common + "a")
        assert call(long_prefix)["suggestions"] == [{"query": common + "a", "count": 1}]
        assert call(long_prefix)["source"] == "postgres"
        # An expired key may represent a new search, even before periodic cleanup.
        sql("UPDATE search_receipts SET received_at = now() - interval '25 hours'")
        call("/search", "different", key)
        assert call("/batch/flush")["rawEventCount"] == 1
        print("PASS: long Unicode prefix lookup and retry key expiry")
        print("PASS: crash recovery, rollback, event-time buckets, cache eviction and replay after commit")


if __name__ == "__main__":
    verify()
