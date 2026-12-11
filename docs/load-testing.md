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

Not recorded yet: the first run of the **Load test** workflow is still in progress.

## What these numbers are not

- The load generator and the service share one machine, so they compete for CPU.
- Idempotency is in memory. With `PostgresIdempotencyStore` each new charge adds two database round trips, and the
  connection pool becomes a second limit to size.
- The processors are in-process sleeps: no sockets, TLS or JSON on the outbound side.
- It is a 45-second run, not a soak test. It says nothing about memory growth or long GC cycles.
- There is no load shedding. Past capacity the queue in front of the charge threads grows without bound. A production
  service should cap queued work and answer 503 with `Retry-After`, which is safe here because nothing was sent.
