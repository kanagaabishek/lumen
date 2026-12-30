package com.lumen.server.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import com.lumen.server.domain.Span;
import com.lumen.server.domain.TraceSummary;
import com.lumen.server.storage.SpanRepository;

class SpanBatchWriterTest {

    static class FakeRepository implements SpanRepository {
        final List<String> saved = new CopyOnWriteArrayList<>();

        @Override
        public void save(Span span) {
            if ("bad".equals(span.getSpanId())) {
                throw new RuntimeException("boom");
            }
            saved.add(span.getSpanId());
        }

        @Override public List<Span> findByTraceId(String traceId) { return List.of(); }
        @Override public List<TraceSummary> findByServiceAndTimeWindow(String s, long f, long t) { return List.of(); }
        @Override public void saveService(String serviceName, long timestampMs) { }
        @Override public List<String> findAllServices() { return List.of(); }
    }

    private static Span span(String id) {
        Span s = new Span();
        s.setSpanId(id);
        return s;
    }

    @Test
    void failingSpanDoesNotLoseRestOfBatch() throws Exception {
        SpanIngestionQueue queue = new SpanIngestionQueue();
        FakeRepository repo = new FakeRepository();
        queue.offer(span("a"));
        queue.offer(span("bad"));
        queue.offer(span("c"));

        SpanBatchWriter writer = new SpanBatchWriter(queue, repo, 2);
        writer.start();
        long deadline = System.currentTimeMillis() + 2000;
        while (repo.saved.size() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        writer.stop();

        assertEquals(2, repo.saved.size());
        assertEquals(0, queue.getQueueDepth());
    }
}
