package com.lumen.server.ingestion;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

import com.lumen.server.domain.Span;

@Component
public class SpanIngestionQueue {

    private final BlockingQueue<Span> queue;
    private final AtomicLong droppedCount = new AtomicLong(0);
    private final AtomicLong ingestedCount = new AtomicLong(0);

    public SpanIngestionQueue() {
        this.queue = new LinkedBlockingQueue<>(10_000); // fixed capacity
    }

    public boolean offer(Span span) {
        if (queue.offer(span)) {
            ingestedCount.incrementAndGet();
            return true;
        }
        droppedCount.incrementAndGet();
        return false;
    }

    // Waits up to timeoutMs for the first span, then takes whatever else is already queued.
    public List<Span> drain(int maxBatch, long timeoutMs) throws InterruptedException {
        List<Span> batch = new ArrayList<>(maxBatch);
        Span first = queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        if (first != null) {
            batch.add(first);
            queue.drainTo(batch, maxBatch - 1);
        }
        return batch;
    }

    public long getDroppedCount() {
        return droppedCount.get();
    }

    public int getQueueDepth() {
        return queue.size();
    }

    public long getIngestedCount() {
        return ingestedCount.get();
    }
}
