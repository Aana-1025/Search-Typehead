"""Repeatable read-only HTTP benchmark. Requires Python 3.10+ and a seeded local API."""

import argparse
import csv
from concurrent.futures import ThreadPoolExecutor
from http.client import HTTPConnection
import json
from math import ceil
from pathlib import Path
from time import perf_counter
from urllib.parse import quote

DATA = Path(__file__).resolve().parents[1] / "data" / "queries.csv"


def prefixes(limit):
    # Use a deterministic spread of actual prefixes, never random strings with no hits.
    result = {}
    with DATA.open(encoding="utf-8", newline="") as source:
        for i, row in enumerate(csv.DictReader(source)):
            query = " ".join(row["query"].lower().split())
            result[query[:min(len(query), 3 + (7 * i) % 24)].rstrip()] = None
            if len(result) == limit:
                return list(result)
    raise ValueError("Requested more distinct prefixes than the CSV provides")


def worker(keys, port):
    samples = []
    connection = HTTPConnection("127.0.0.1", port, timeout=10)
    try:
        for key in keys:
            start = perf_counter()
            connection.request("GET", "/suggest?q=" + quote(key, safe=""))
            response = connection.getresponse()
            body = response.read()
            ms = (perf_counter() - start) * 1000
            result = json.loads(body)
            rows = result["suggestions"]
            if (response.status != 200 or result["prefix"] != key or
                    result["source"] not in {"cache", "postgres"} or
                    not 1 <= len(rows) <= 10 or result["count"] != len(rows) or
                    any(not " ".join(r["query"].lower().split()).startswith(key) for r in rows) or
                    any(a["count"] < b["count"] for a, b in zip(rows, rows[1:]))):
                raise ValueError(f"Unexpected response for {key!r}: {body[:200]}")
            samples.append((ms, result["source"]))
    finally:
        connection.close()
    return samples


def measure(keys, clients, port):
    start = perf_counter()
    with ThreadPoolExecutor(max_workers=clients) as pool:
        jobs = [pool.submit(worker, keys[i::clients], port) for i in range(clients)]
        samples = [sample for job in jobs for sample in job.result()]
    elapsed = perf_counter() - start
    values = sorted(ms for ms, _ in samples)
    return {
        "requests": len(samples),
        "cache_hits": sum(source == "cache" for _, source in samples),
        "requests_per_second": round(len(samples) / elapsed, 1),
        **{f"p{p}_ms": round(values[ceil(p / 100 * len(values)) - 1], 2) for p in (50, 95, 99)},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--clients", type=int, default=16)
    parser.add_argument("--prefixes", type=int, default=1000)
    parser.add_argument("--repeats", type=int, default=10)
    parser.add_argument("--port", type=int, default=8082)
    args = parser.parse_args()
    if not (1 <= args.clients <= min(args.prefixes, 256) and args.repeats > 0):
        parser.error("Use 1–256 clients, at least one prefix per client and positive repeats")
    keys = prefixes(args.prefixes)
    print("BENCHMARK " + json.dumps({
        "clients": args.clients,
        "first_pass": measure(keys, args.clients, args.port),
        "repeat_pass": measure(keys * args.repeats, args.clients, args.port),
    }))


if __name__ == "__main__":
    main()
