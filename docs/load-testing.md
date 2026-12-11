# Load testing

`payments-sample-service` puts the library behind HTTP so it can be driven under load:

```
k6 ──► Ktor/Netty ──► charge dispatcher ──► idempotency lease ──► router ──► Meridian / Tessera (mocks)
        event loop     CHARGE_THREADS         in memory            breakers     sleep to simulate latency
```

## Running it

```bash
./loadtest/run.sh                              # three scenarios, about 4 minutes
DURATION_S=15 WARMUP_S=5 ./loadtest/run.sh     # quick smoke run
```

The script builds the service, starts a fresh process per scenario, runs [`loadtest/charges.js`](../loadtest/charges.js)
and writes `build/load-test/results.md`. It uses a local `k6` if one is installed and the `grafana/k6` Docker image
otherwise (host networking, so Linux). The **Load test** GitHub Actions workflow runs the same script on demand and on
pull requests that touch it.

## What is measured

- **Open model.** k6 starts new charges at a constant arrival rate whether or not earlier ones have finished. A closed
  model (N users in a loop) offers less load as the server slows, which hides the latency being measured.
- **Traffic mix.** Every iteration creates one new charge. 10% then re-send it with the same key (a client retry), and
  5% send two identical requests at once (a double click).
- **Warm-up excluded.** The same traffic runs for 15 s first and is reported separately, so JIT compilation doesn't
  land in the p99.
- **Latency** is for first requests only. Replays never reach a processor, so mixing them in would flatter the
  percentiles; they have their own column.
- **Correctness is asserted under load:** a replay returns the original charge id and is marked `Idempotent-Replayed`,
  and concurrent duplicates never produce two charge ids. A single violation fails the run.

The processors are synthetic (`LoadTestModel`): 98% of calls take 40-120 ms and 2% take 300-800 ms, 8% of charges
decline, and the primary also answers 503 to 1% of calls (which cascade) and drops 0.2% of connections. Without any
service overhead that model gives a **p50 of about 81 ms, a p99 of about 550 ms and a mean of about 90 ms**. Compare the
measurements with those figures: the difference is what the service and the machine add.

## Results

Measured on 2026-12-11 on a GitHub-hosted `ubuntu-latest` runner (4 vCPU) with Temurin 21, a 1 GB heap and
k6 1.0.0, at commit `ec9dec4`
([run](https://github.com/sidchi/kotlin-payments-lib/actions/runs/48781382017)). "Offered" counts new charges;
"Requests/s" is higher because it includes replays and duplicates.

| Scenario | Offered | Requests/s | p50 | p95 | p99 | max | replay p99 | 503 | unexpected | dropped |
|---|---|---|---|---|---|---|---|---|---|---|
| 256 threads | 1000/s | 1146/s | 82 ms | 119 ms | 555 ms | 855 ms | 1 ms | 0.26% | 0.00% | 0 |
| 64 threads | 1000/s | 779/s | 1913 ms | 2009 ms | 2370 ms | 2728 ms | 1918 ms | 0.33% | 0.00% | 13142 |
| 256 threads, double load | 2000/s | 2297/s | 82 ms | 119 ms | 550 ms | 880 ms | 3 ms | 0.32% | 0.00% | 26 |

Every correctness check passed in all three scenarios, including the overloaded one: no replay returned a different
charge and no concurrent duplicate created a second one.

## Reading them

**The latency is the processors'.** At 256 threads the measured p50, p95 and p99 (82 / 119 / 555 ms) sit on the
model's own 81 / 118 / 550 ms, at both 1,000 and 2,000 new charges per second. What the lease, router, metrics and HTTP
layer add is too small to separate from the model at millisecond resolution.

**Thread count is the capacity limit.** A charge holds a thread for about 90 ms, so 64 threads (the default size of
`Dispatchers.IO`) can finish only about 64 / 0.09 = 710 charges per second. Offered 1,000, the service completed
roughly 680 (779 requests/s including replays and duplicates), the p50 went from 82 ms to 1.9 s, and k6 hit its cap of
1,500 virtual users and could not start 13,142 iterations. The latencies in that row are a floor: with no cap on the
load generator, the queue would have kept growing. By the same arithmetic 256 threads run out at about 2,800 charges
per second; this test did not push that far.

**Replays queue too.** A replay never calls a processor and normally takes about 1 ms, but under overload its p99 was
1.9 s, because it waits for the same threads as new charges. A client retrying because the service is slow therefore
gets no quick answer. Giving key lookups their own dispatcher would fix that, at the cost of a second pool to size.

**A capability gap, found by the load test.** The first run failed its error threshold: about 0.3% of requests got a
503. The primary rejects 1% of calls, which should cascade, but Tessera does not settle in GBP, so the third of traffic
that is GBP has only one route. The router was behaving correctly and the threshold was wrong. The script now reports
503s separately and asserts that every one of them is a GBP charge. In production, this is the argument for checking
that each currency you sell in has at least two processors.

## What these numbers are not

- The load generator and the service share one machine, so they compete for CPU.
- Idempotency is in memory. With `PostgresIdempotencyStore` each new charge adds two database round trips, and the
  connection pool becomes a second limit to size.
- The processors are in-process sleeps: no sockets, TLS or JSON on the outbound side.
- It is a 45-second run, not a soak test. It says nothing about memory growth or long GC cycles.
- There is no load shedding. Past capacity the queue in front of the charge threads grows without bound. A production
  service should cap queued work and answer 503 with `Retry-After`, which is safe here because nothing was sent.
