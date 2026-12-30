# Load test report: Lumen span ingestion

## Summary
Sustained ingestion went from **466 spans/s** to about **30,000 spans/s** (peak 34,400 spans/s) with no span lost between acceptance and Cassandra. That is roughly 65-70x faster than the original code. Rows were counted in Cassandra for the 100k baseline and the 350k run at 16 threads. The other runs rely on the app's own counters.

## Setup
- **Pipeline:** OTLP gRPC (port 9090) -> `SpanIngestionQueue` (10,000 slots) -> `SpanBatchWriter` -> Cassandra.
- **Machine:** Windows 11 laptop, 12 logical cores. The app, Cassandra and the load client all ran on the same machine.
- **Database:** Cassandra 4.1 in Docker, one node, replication factor 1.
- **Writer:** batches of up to 500 spans, async writes through the Datastax driver, driver cap of 256 concurrent requests.
- **Load client:** 4 sender threads, 100 spans per request. It keeps the queue at about 6,000 (60% full), so the server is the bottleneck and not the client. Spans come in traces of 1 root plus 4 children, across 5 services.
- **Method:** a 50,000-span warm-up and then a 300,000-span measured run for each writer thread count, on a fresh app against truncated tables. The rate is accepted spans divided by the time until the queue is empty.

## Before and after the writer fix
| Version | Spans in test | Time to drain | Rate |
|---|---|---|---|
| Original (commit `e5abd6b`) | 100,000 | 214.6 s | **466 spans/s** |
| Fixed, 2 writer threads | 100,000 | 8.6 s | 11,637 spans/s |

The 11,637 figure came from the first, single-threaded load client, and the later sweep showed that client was limiting it. The original was measured with the same first client. At 214 s it was clearly the server that was slow, so the comparison is fair for the baseline. The original code was not rerun with the stronger client.

## Writer thread sweep (300k spans each, stronger client)
| Writer threads | Rate (spans/s) | Spans dropped |
|---|---|---|
| 1 | 23,001 | 0 |
| 2 | 29,570 | 1,100 |
| 4 | 27,229 | 100 |
| 8 | 33,413 | 0 |
| 16 | 34,416 | 0 |

- Going from 1 to 8 threads gives about 45% more. Beyond 8 it flattens at about 33-34k.
- The 2-thread result beating the 4-thread one is noise, since each point is one run. Read the plateau as "about 30-34k".
- **Dropped:** The sender tops the queue up in 100-span steps, so it sometimes overshoots the 10,000-slot limit. Those spans are counted as dropped and shown to the client as rejected. The rates above count accepted spans only.
- A later run with all the final code (4 threads, 300k spans) gave **26,240 spans/s**.

## Data integrity
- **Rows in Cassandra:** After the 16-thread run: 350,000 spans, equal to 50k + 300k sent. After the 100k baseline: 100,000. The 20,000 `trace_index` rows after the 100k run match one root span per five.
- **Counters:** After each healthy run, `spans_ingested_total` = `spans_written_total`, `spans_write_failed_total` = 0, and `queue_depth` = 0.
- **Errors:** No write errors in any healthy-run log.

## Failure behaviour (Cassandra stopped about 3 s into a 200k-span run)
| Version | Accepted | Written | Failed | Rejected at the door |
|---|---|---|---|---|
| Before retries | 200,000 | 45,109 | 154,891 (all within ~5 s) | 0 |
| With retries | 198,700 | 29,495 | 169,205 | 1,300 |

- At the end of the retry run the counters balance exactly: 646,600 ingested = 477,395 written + 169,205 failed + 0 queued.
- With retries, a failing batch is attempted 3 times, so writers slow to about 3.6k spans/s and the queue stays bounded. The client sees rejections instead of silent loss.
- Retries only help with brief errors. A 55 s outage still loses the spans that were already accepted.

## Reliability changes
- Failed spans are retried up to 3 times with a short backoff, and never put back into the queue, so there is no retry loop.
- On shutdown the queue is flushed, and the writer stops after the gRPC server. The unit test covers it. A real graceful restart was not tried.

## What these numbers don't show
- One node, replication factor 1, all on one laptop. It is a single-machine figure and says nothing about a cluster or a production load.
- The plateau at about 33-34k was not traced to a cause. It could be Cassandra in Docker, the load client sharing the CPU, or the driver's 256-request cap. They were not tested separately.
- Each configuration was measured once, so differences of less than about 15% between thread counts are noise.
- The load is synthetic: small spans, 5 services, one text attribute set. Real spans are larger.
- The queue is in memory. A crash (as opposed to a graceful stop) loses whatever was queued.
