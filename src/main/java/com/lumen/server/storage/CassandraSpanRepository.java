package com.lumen.server.storage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import com.lumen.server.domain.Span;
import com.lumen.server.domain.TraceSummary;

@Repository
@ConditionalOnProperty(name = "cassandra.enabled", havingValue = "true", matchIfMissing = false)
public class CassandraSpanRepository implements SpanRepository {

    private final CqlSession session;
    private final PreparedStatement insertSpan;
    private final PreparedStatement insertTraceIndex;
    private final PreparedStatement findByTraceId;
    private final PreparedStatement findByServiceBucket;
    private final PreparedStatement insertService;
    private final PreparedStatement findAllServices;

    private static final long SERVICE_WRITE_INTERVAL_MS = 60_000;
    private final Map<String, Long> lastServiceWrite = new ConcurrentHashMap<>();

    public CassandraSpanRepository(CqlSession session) {
        this.session = session;
        this.insertSpan = session.prepare(
            "INSERT INTO lumen.spans " +
            "(trace_id, span_id, parent_span_id, service_name, operation_name, " +
            "start_time_nano, end_time_nano, duration_ms, attributes, has_error) " +
            "VALUES (:trace_id, :span_id, :parent_span_id, :service_name, :operation_name, " +
            ":start_time_nano, :end_time_nano, :duration_ms, :attributes, :has_error)"
        );
        this.insertTraceIndex = session.prepare(
            "INSERT INTO lumen.trace_index " +
            "(service_name, bucket, start_time_ms, trace_id, duration_ms, has_error, root_operation) " +
            "VALUES (:service_name, :bucket, :start_time_ms, :trace_id, :duration_ms, :has_error, :root_operation)"
        );
        this.findByTraceId = session.prepare("SELECT * FROM lumen.spans WHERE trace_id = ?");
        this.findByServiceBucket = session.prepare(
            "SELECT service_name, bucket, start_time_ms, trace_id, duration_ms, has_error, root_operation " +
            "FROM lumen.trace_index " +
            "WHERE service_name = ? AND bucket = ? " +
            "AND start_time_ms >= ? AND start_time_ms <= ?"
        );

        this.insertService = session.prepare(
            "INSERT INTO lumen.services (service_name, last_seen_ms) VALUES (?, ?)"
        );
        this.findAllServices = session.prepare(
            "SELECT service_name FROM lumen.services"
        );
    }

    @Override
    public void save(Span span) {
        for (BoundStatement stmt : statementsFor(span)) {
            session.execute(stmt);
        }
        saveServiceIfStale(span.getServiceName(), span.getStartTimeByNano() / 1_000_000);
    }

    // Sends every statement of every span without waiting, then waits for all of them once.
    @Override
    public List<Span> saveAll(List<Span> spans) {
        List<Span> failed = new ArrayList<>();
        List<Span> sent = new ArrayList<>(spans.size());
        List<CompletableFuture<Void>> pending = new ArrayList<>(spans.size());
        for (Span span : spans) {
            try {
                CompletableFuture<?>[] futures = statementsFor(span).stream()
                    .map(stmt -> session.executeAsync(stmt).toCompletableFuture())
                    .toArray(CompletableFuture[]::new);
                saveServiceIfStale(span.getServiceName(), span.getStartTimeByNano() / 1_000_000);
                sent.add(span);
                pending.add(CompletableFuture.allOf(futures));
            } catch (Exception e) {
                // Could not even build/send this span: report it as failed, keep going with the rest
                System.err.println("Span write failed: " + e.getMessage());
                failed.add(span);
            }
        }

        for (int i = 0; i < pending.size(); i++) {
            try {
                pending.get(i).join();
            } catch (Exception e) {
                System.err.println("Span write failed: " + e.getMessage());
                failed.add(sent.get(i));
            }
        }
        return failed;
    }

    // The span insert, plus a trace_index insert if this is a root span.
    private List<BoundStatement> statementsFor(Span span) {
        List<BoundStatement> statements = new ArrayList<>(2);
        Map<String, String> attributes = span.getAttributes() != null ? span.getAttributes() : new HashMap<>();

        BoundStatement boundSpan = insertSpan.bind()
            .setString("trace_id", span.getTraceId())
            .setString("span_id", span.getSpanId())
            .setString("parent_span_id", span.getParentSpanId())
            .setString("service_name", span.getServiceName())
            .setString("operation_name", span.getOperationName())
            .setLong("start_time_nano", span.getStartTimeByNano())
            .setLong("end_time_nano", span.getEndTimeNano())
            .setLong("duration_ms", (span.getEndTimeNano() - span.getStartTimeByNano()) / 1_000_000)
            .setMap("attributes", attributes, String.class, String.class)
            .setBoolean("has_error", span.isHasError());

        statements.add(boundSpan);

        // Write to trace_index if this is a root span
        if (span.getParentSpanId() == null || span.getParentSpanId().isEmpty()) {
            long bucket = span.getStartTimeByNano() / (3_600_000_000_000L); // bucket by hour

            BoundStatement boundIndex = insertTraceIndex.bind()
                .setString("service_name", span.getServiceName())
                .setLong("bucket", bucket)
                .setLong("start_time_ms", span.getStartTimeByNano() / 1_000_000)
                .setString("trace_id", span.getTraceId())
                .setLong("duration_ms", (span.getEndTimeNano() - span.getStartTimeByNano()) / 1_000_000)
                .setBoolean("has_error", span.isHasError())
                .setString("root_operation", span.getOperationName());

            statements.add(boundIndex);
        }

        return statements;
    }

    // The services table only needs one row per service, so skip the write
    // if this service was already written recently.
    private void saveServiceIfStale(String serviceName, long timestampMs) {
        long now = System.currentTimeMillis();
        Long last = lastServiceWrite.get(serviceName);
        if (last == null || now - last > SERVICE_WRITE_INTERVAL_MS) {
            saveService(serviceName, timestampMs);
            lastServiceWrite.put(serviceName, now);
        }
    }

    @Override
    public List<Span> findByTraceId(String traceId) {
        var resultSet = session.execute(this.findByTraceId.bind(traceId));

        return resultSet.all().stream()
            .map(row -> mapRowToSpan(row))
            .toList();
    }

    @Override
    public List<TraceSummary> findByServiceAndTimeWindow(String serviceName, long fromMs, long toMs) {
        List<TraceSummary> results = new ArrayList<>();

        long bucketFrom = fromMs / 3_600_000L;
        long bucketTo = toMs / 3_600_000L;

        for (long bucket = bucketFrom; bucket <= bucketTo; bucket++) {
            var resultSet = session.execute(findByServiceBucket.bind(serviceName, bucket, fromMs, toMs));
            resultSet.forEach(row -> results.add(mapRowToTraceSummary(row)));
        }

        return results;
    }

    private Span mapRowToSpan(com.datastax.oss.driver.api.core.cql.Row row) {
        Span span = new Span();
        span.setTraceId(row.getString("trace_id"));
        span.setSpanId(row.getString("span_id"));
        span.setParentSpan(row.getString("parent_span_id"));
        span.setServiceName(row.getString("service_name"));
        span.setOperationName(row.getString("operation_name"));
        span.setStartTimeNano(row.getLong("start_time_nano"));
        span.setEndTimeNano(row.getLong("end_time_nano"));
        span.setAttributes(row.getMap("attributes", String.class, String.class));
        span.setHasError(row.getBoolean("has_error"));
        return span;
    }

    private TraceSummary mapRowToTraceSummary(com.datastax.oss.driver.api.core.cql.Row row) {
        TraceSummary summary = new TraceSummary();
        summary.setServiceName(row.getString("service_name"));
        summary.setBucket(row.getLong("bucket"));
        summary.setStartTimeMs(row.getLong("start_time_ms"));
        summary.setTraceId(row.getString("trace_id"));
        summary.setDurationMs(row.getLong("duration_ms"));
        summary.setHasError(row.getBoolean("has_error"));
        summary.setRootOperation(row.getString("root_operation"));
        return summary;
    }

    @Override
    public void saveService(String serviceName, long timestampMs) {
        session.execute(insertService.bind(serviceName, timestampMs));
    }

    @Override
    public List<String> findAllServices() {
        var resultSet = session.execute(findAllServices.bind());
        List<String> services = new ArrayList<>();
        resultSet.forEach(row -> services.add(row.getString("service_name")));
        return services;
    }
}