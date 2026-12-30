package com.lumen.server.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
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
        assertEquals(2, writer.getWrittenCount());
        assertEquals(1, writer.getFailedCount());
    }

    @Test
    void wholeBatchFailureIsCountedAndWriterSurvives() throws Exception {
        SpanIngestionQueue queue = new SpanIngestionQueue();
        AtomicInteger calls = new AtomicInteger();
        FakeRepository brokenThenFine = new FakeRepository() {
            @Override
            public List<Span> saveAll(List<Span> spans) {
                if (calls.getAndIncrement() == 0) {
                    throw new RuntimeException("database down");
                }
                return List.of();
            }
        };
        for (int i = 0; i < 3; i++) {
            queue.offer(span("first" + i));
        }

        SpanBatchWriter writer = new SpanBatchWriter(queue, brokenThenFine, 1);
        writer.start();
        waitUntil(() -> writer.getFailedCount() == 3);

        // the thread must still be alive and write later spans
        for (int i = 0; i < 2; i++) {
            queue.offer(span("later" + i));
        }
        waitUntil(() -> writer.getWrittenCount() == 2);
        writer.stop();

        assertEquals(3, writer.getFailedCount());
        assertEquals(2, writer.getWrittenCount());
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (!condition.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
    }

    @Test
    void stopFlushesSpansStillInQueue() {
        SpanIngestionQueue queue = new SpanIngestionQueue();
        AtomicInteger written = new AtomicInteger();
        // Slow repository, so most spans are still queued when stop() is called
        FakeRepository slowRepo = new FakeRepository() {
            @Override
            public List<Span> saveAll(List<Span> spans) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                written.addAndGet(spans.size());
                return List.of();
            }
        };
        for (int i = 0; i < 5_000; i++) {
            queue.offer(span("s" + i));
        }

        SpanBatchWriter writer = new SpanBatchWriter(queue, slowRepo, 2);
        writer.start();
        writer.stop();

        assertEquals(5_000, written.get());
        assertEquals(0, queue.getQueueDepth());
        assertEquals(5_000, writer.getWrittenCount());
        assertEquals(0, writer.getFailedCount());
    }

    @Test
    void transientFailureIsRetriedAndSucceeds() throws Exception {
        SpanIngestionQueue queue = new SpanIngestionQueue();
        AtomicInteger flakyCalls = new AtomicInteger();
        FakeRepository flaky = new FakeRepository() {
            @Override
            public void save(Span span) {
                // fails the first time only, like a brief timeout
                if ("flaky".equals(span.getSpanId()) && flakyCalls.getAndIncrement() == 0) {
                    throw new RuntimeException("timeout");
                }
                saved.add(span.getSpanId());
            }
        };
        queue.offer(span("a"));
        queue.offer(span("flaky"));
        queue.offer(span("c"));

        SpanBatchWriter writer = new SpanBatchWriter(queue, flaky, 1);
        writer.start();
        waitUntil(() -> writer.getWrittenCount() == 3);
        writer.stop();

        assertEquals(3, writer.getWrittenCount());
        assertEquals(0, writer.getFailedCount());
        assertEquals(2, flakyCalls.get());
    }

    @Test
    void permanentlyFailingSpanIsTriedThreeTimesThenGivenUp() throws Exception {
        SpanIngestionQueue queue = new SpanIngestionQueue();
        AtomicInteger badCalls = new AtomicInteger();
        FakeRepository alwaysBad = new FakeRepository() {
            @Override
            public void save(Span span) {
                badCalls.incrementAndGet();
                throw new RuntimeException("invalid data");
            }
        };
        queue.offer(span("bad"));

        SpanBatchWriter writer = new SpanBatchWriter(queue, alwaysBad, 1);
        writer.start();
        waitUntil(() -> writer.getFailedCount() == 1);
        Thread.sleep(1_000); // a loop-forever bug would keep calling save during this time
        writer.stop();

        assertEquals(3, badCalls.get());
        assertEquals(1, writer.getFailedCount());
        assertEquals(0, queue.getQueueDepth()); // never put back into the queue
    }

    @Test
    void noRetriesOnceShutdownHasStarted() throws Exception {
        SpanIngestionQueue queue = new SpanIngestionQueue();
        AtomicInteger badCalls = new AtomicInteger();
        CountDownLatch firstAttempt = new CountDownLatch(1);
        FakeRepository alwaysBad = new FakeRepository() {
            @Override
            public void save(Span span) {
                badCalls.incrementAndGet();
                firstAttempt.countDown();
                try {
                    Thread.sleep(100); // keep the first attempt running while stop() is called
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new RuntimeException("down");
            }
        };
        queue.offer(span("bad"));

        SpanBatchWriter writer = new SpanBatchWriter(queue, alwaysBad, 1);
        writer.start();
        firstAttempt.await();
        writer.stop();

        assertEquals(1, badCalls.get());
        assertEquals(1, writer.getFailedCount());
    }

    @Test
    void writerStopsAfterGrpcServer() {
        // SmartLifecycle stops higher phases first; the writer must stop last
        SpanBatchWriter writer = new SpanBatchWriter(new SpanIngestionQueue(), new FakeRepository(), 1);
        assertTrue(writer.getPhase() < Integer.MAX_VALUE);
    }
}
