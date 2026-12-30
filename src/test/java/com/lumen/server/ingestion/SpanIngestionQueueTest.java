package com.lumen.server.ingestion;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import com.lumen.server.domain.Span;

class SpanIngestionQueueTest {

    @Test
    void fullQueueCountsDroppedSpans() {
        SpanIngestionQueue queue = new SpanIngestionQueue();
        for (int i = 0; i < 10_000; i++) {
            assertTrue(queue.offer(new Span()));
        }

        assertEquals(false, queue.offer(new Span()));
        assertEquals(10_000, queue.getIngestedCount());
        assertEquals(1, queue.getDroppedCount());
    }

    @Test
    void drainOnEmptyQueueWaitsThenReturnsEmpty() throws Exception {
        SpanIngestionQueue queue = new SpanIngestionQueue();

        long start = System.nanoTime();
        List<Span> batch = queue.drain(500, 50);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertTrue(batch.isEmpty());
        assertTrue(elapsedMs >= 40, "should have waited for the timeout, waited " + elapsedMs + " ms");
    }

    @Test
    void drainWakesAsSoonAsSpanArrives() throws Exception {
        SpanIngestionQueue queue = new SpanIngestionQueue();
        Thread producer = new Thread(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
            }
            queue.offer(new Span());
        });
        producer.start();

        long start = System.nanoTime();
        List<Span> batch = queue.drain(500, 5_000);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertEquals(1, batch.size());
        assertTrue(elapsedMs < 2_000, "should wake on arrival, not wait the full timeout: " + elapsedMs + " ms");
    }

    @Test
    void drainRespectsMaxBatch() throws Exception {
        SpanIngestionQueue queue = new SpanIngestionQueue();
        for (int i = 0; i < 700; i++) {
            queue.offer(new Span());
        }

        assertEquals(500, queue.drain(500, 50).size());
        assertEquals(200, queue.getQueueDepth());
    }
}
