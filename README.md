# Lumen — Distributed Trace Analysis System

## What is Lumen?

Lumen is a self-hosted distributed tracing system that collects, stores, 
and analyzes traces from your microservices. It tells you not just what 
happened in a request — but exactly where time was lost, which service 
caused the slowdown, and what the critical path through your system looks like.

## What Problem Does It Solve?

In a distributed system, a single user request can touch 10 different 
services. When that request is slow or fails, finding the root cause means 
manually correlating logs across all 10 services — which can take hours.

Lumen solves this by:
- Collecting spans from every service automatically via OpenTelemetry
- Reconstructing the full request tree showing parent-child relationships
- Computing the critical path — the chain of spans that determined total duration
- Identifying the bottleneck span — the single operation consuming the most time
- Detecting gaps — periods where a service was idle between calls

A request that took 450ms is no longer a mystery. Lumen shows you:
"74% of time was spent in inventory-service → SELECT * FROM products. 
Everything else was fast."

## Who Uses It?

Any team running microservices who wants to understand latency without 
paying for Datadog or New Relic. Lumen is self-hosted — your trace data 
never leaves your infrastructure.


# Architecture
![Architecture Diagram](</docs/images/Architecture-diagram.png>)

*The batch writer runs as a small pool of threads that wait on the queue and write each batch to Cassandra asynchronously.*

![FLOW DIAGRAM](<./docs/images/Flow-diagram.png>)

## UI

![Lumen Trace Explorer](docs/images/ui-trace-detail.png)

A built-in trace explorer is available at `http://localhost:8080` 
after starting with `docker-compose up`. No separate deployment needed.

- Browse traces by service
- Filter by time range (15m, 1h, 3h, 24h)
- Waterfall diagram with critical path highlighted in amber
- Bottleneck span highlighted in red with percentage of total duration
- Gap detection showing idle time between operations

## How to Run

### Prerequisites
- Docker and Docker Compose

### Start
```bash
docker-compose up
```
Cassandra starts, schema initializes automatically, Lumen starts on ports 8080 and 9090.

### Send traces from your app
```javascript
// Node.js
const exporter = new OTLPTraceExporter({ url: 'http://localhost:9090' });
```
```python
# Python
exporter = OTLPSpanExporter(endpoint="http://localhost:9090", insecure=True)
```
```java
// Java — application.properties
otel.exporter.otlp.endpoint=http://localhost:9090
```

### Configuration

| Setting | Default | What it does |
|---------|---------|--------------|
| `cassandra.enabled` | `true` | Turns on Cassandra storage |
| `CASSANDRA_CONTACT_POINTS` | `localhost` | Cassandra host |
| `CASSANDRA_PORT` | `9042` | Cassandra port |
| `CASSANDRA_DC` | `datacenter1` | Cassandra local datacenter |
| `grpc.server.port` | `9090` | Port for OTLP/gRPC ingestion |
| `lumen.writer.threads` | `2` | Number of background writer threads |

## Integrations

| Language | Guide |
|----------|-------|
| Java / Spring Boot | [docs/integrations/java.md](docs/integrations/java.md) |
| Node.js | [docs/integrations/node.md](docs/integrations/node.md) |
| Python | [docs/integrations/python.md](docs/integrations/python.md) |

Any OpenTelemetry-compatible SDK works — point the OTLP exporter 
at `http://your-lumen-host:9090`.



## Engineering Decisions

### Why Cassandra over Postgres
Tracing is a write-heavy, append-only workload. A span is written once and never updated, spans arrive in time order, and after a week nobody needs them. Cassandra is built for exactly that shape: a write goes to a commit log and an in-memory table first and is flushed to disk later as sequential files, so there are no row locks to wait on and no read before write.

The data model follows the same idea. The `spans` table is partitioned by `trace_id` and sorted by start time, so loading a trace is one partition read, however big the cluster gets.

Postgres is a great fit for relational data with updates and joins. Traces are a different shape, so Lumen uses the database that matches it.

Cassandra also expires data on its own. Spans and the trace index have a 7 day TTL and the service list 30 days, so there is no cleanup job to run. And when write volume grows, you add nodes.


### Why two tables
In Cassandra, a secondary index on service_name in the spans table causes a scatter-gather query — Cassandra asks every node "do you have checkout spans?" At 10 nodes that's 10 network calls. At 100 nodes it's 100. Performance degrades as the cluster grows.

A separate table partitioned by service_name means one targeted partition lookup regardless of cluster size. The index holds one entry per trace, written from its root span.

### Why time bucketing
Partitioning trace_index by service_name alone creates a hot partition — all checkout-service traces land on one Cassandra node while others sit idle. At 1,000 requests/hour over 7 days, that's 168,000 rows on a single node.

Bucketing by hour distributes the load: (checkout-service, hour-499600) and (checkout-service, hour-499601) are separate partitions on separate nodes. With a 7 day TTL that's about 168 live partitions per service, spread across the cluster. Queries for "last 1 hour" touch exactly 1-2 partitions regardless of total data size.

### Why gRPC for ingestion
Lumen is an OpenTelemetry backend, and OpenTelemetry exporters speak OTLP — which runs over gRPC. So Lumen's ingestion endpoint is OTLP over gRPC, and any OpenTelemetry SDK can send to it with no custom agent or adapter. Point the exporter at port 9090 with the gRPC protocol and you're done (the integration guides show how).

gRPC uses Protocol Buffers — a compact, schema-enforced binary format. Malformed data fails at deserialization rather than being silently stored as garbage. HTTP/2 multiplexing allows many requests over one connection, unlike HTTP/1.1 which requires one connection per request.

### Why async ingestion queue
Synchronous writes mean gRPC threads block waiting for Cassandra. At 10,000 spans/second with 10ms writes, you need 100 concurrent threads just to keep up — the gRPC pool exhausts and requests fail.

LinkedBlockingQueue decouples ingestion from writes. gRPC threads call `offer()` — which returns immediately whether the queue accepts or drops the span — and move on. A small pool of writer threads (`lumen.writer.threads`, default 2) waits on the queue, takes up to 500 spans at a time and sends the whole batch to Cassandra asynchronously, so one slow write never holds up the rest. On shutdown the queue is drained before the process exits.

When the queue is full, spans are dropped and a counter increments. That counter is visible at `/api/metrics`, next to the written and write-failed counts. The system stays responsive under load; operators see the numbers and scale accordingly.

### Why interval union for self time
Services make parallel downstream calls. Naive self-time calculation 
sums child durations — which double-counts overlapping time and 
produces negative results:

parent [10ms → 70ms] = 60ms duration
child-A [10ms → 50ms] = 40ms
child-B [30ms → 70ms] = 40ms

Naive sum:     60 - (40+40) = -20ms — impossible
Interval union: merge [10,50] and [30,70] = [10,70] = 60ms covered
Self time:     60 - 60 = 0ms — parent was entirely waiting on children

Interval union correctly computes the actual covered time regardless 
of how many children overlap.

### Why writes and retries are simple
Each span goes into the `spans` table, root spans also go into `trace_index`, and the service name into `services`. What happens if one of those writes hits a Cassandra node hiccup?

Cassandra writes are idempotent (writing the same data twice produces the same result), so the writer just retries. A span that fails is retried a few times with a short pause, and no duplicates are created. The three tables are written independently rather than through a `BATCH`: a batch spanning several partitions would slow the write path down, so Lumen relies on idempotent retries instead.

## Performance

On a laptop with a single-node Cassandra, Lumen sustains around 30,000 spans/second (peaking at 34,000), up from about 470 spans/second before the writer was reworked with async batched writes, a multi-threaded writer and a cached service registry. The full setup and numbers are in [docs/load-test-report.md](docs/load-test-report.md).

## API Reference

| Method | Endpoint | Description |
|--------|----------|-------------|
| POST | gRPC :9090/TraceService/Export | Ingest spans (OpenTelemetry format) |
| GET | /api/traces/{traceId} | Full trace with critical path and bottleneck |
| GET | /api/traces?service=X&from=Y&to=Z | List traces for a service in time window |
| GET | /api/services | List all services that have sent traces |
| GET | /api/metrics | Queue depth, ingested, dropped, written and write-failed counts |
| GET | /api/health | Server health check |

## What's Next

**Tail-based sampling** — Currently Lumen stores 100% of traces. At production scale this is expensive. Tail-based sampling buffers spans in memory and only persists traces that were slow or errored — keeping the interesting traces and dropping the noise.

**Distributed ingestion** — Replace the in-memory queue with Kafka. Multiple Lumen instances consume from the same topic, enabling horizontal scaling of the write path.

**Service dependency graph** — Build a graph showing which services 
call which other services, with edge weights showing call frequency 
and average latency between them.

**Alert rules** — Notify when p99 latency for a service exceeds a threshold for N consecutive minutes.

**OTLP/HTTP endpoint** — Accept OTLP over HTTP as well as gRPC, so SDKs that default to HTTP work without any exporter change.

**Ordered index writes** — Write each span first and its trace-index entry right after, so the trace list only ever shows traces whose spans are stored.

