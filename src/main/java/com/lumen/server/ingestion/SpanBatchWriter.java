package com.lumen.server.ingestion;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import com.lumen.server.domain.Span;
import com.lumen.server.storage.SpanRepository;

@Component
public class SpanBatchWriter implements SmartLifecycle {

    private static final int BATCH_SIZE = 500;
    private static final long IDLE_WAIT_MS = 100;
    private static final int MAX_ATTEMPTS = 3;          // first try + 2 retries
    private static final long RETRY_BACKOFF_MS = 200;   // waits 200 ms, then 400 ms
    private static final long FLUSH_TIMEOUT_MS = 5000;
    private static final long JOIN_TIMEOUT_MS = 10_000; // longer than the flush limit

    private final SpanIngestionQueue ingestionQueue;
    private final SpanRepository repository;
    private final int writerThreads;
    private final List<Thread> threads = new ArrayList<>();
    private final AtomicLong writtenCount = new AtomicLong(0);
    private final AtomicLong failedCount = new AtomicLong(0);
    private volatile boolean running = false;

    public SpanBatchWriter(SpanIngestionQueue ingestionQueue,
                           SpanRepository repository,
                           @Value("${lumen.writer.threads:2}") int writerThreads) {
        this.ingestionQueue = ingestionQueue;
        this.repository = repository;
        this.writerThreads = writerThreads;
    }

    @Override
    public void start() {
        running = true;
        for (int i = 0; i < writerThreads; i++) {
            Thread t = new Thread(this::writeLoop, "span-batch-writer-" + i);
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
        System.out.println("SpanBatchWriter started with " + writerThreads + " threads");
    }

    private void writeLoop() {
        while (running) {
            List<Span> batch = List.of();
            try {
                // Blocks inside the queue while it is empty, wakes as soon as a span arrives
                batch = ingestionQueue.drain(BATCH_SIZE, IDLE_WAIT_MS);

                if (batch.isEmpty()) {
                    continue;
                }

                // saveAll isolates failures per span; failed spans are retried a few times
                List<Span> failed = saveWithRetry(batch);
                int written = batch.size() - failed.size();
                record(batch, written);
                System.out.println("Wrote batch of: " + written + "/" + batch.size());

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                // The whole batch failed (saveAll threw), so none of it was written
                failedCount.addAndGet(batch.size());
                // Never let the writer thread die; pause briefly so a down database doesn't cause a hot loop
                System.err.println("Batch write failed: " + e.getMessage());
                try {
                    Thread.sleep(IDLE_WAIT_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        flushRemaining();
    }

    // On shutdown, write whatever is still queued so accepted spans are not lost.
    private void flushRemaining() {
        long deadline = System.nanoTime() + FLUSH_TIMEOUT_MS * 1_000_000;
        List<Span> batch = List.of();
        try {
            while (System.nanoTime() < deadline) {
                batch = ingestionQueue.drain(BATCH_SIZE, 0);
                if (batch.isEmpty()) {
                    return;
                }
                int written = batch.size() - saveWithRetry(batch).size();
                record(batch, written);
                System.out.println("Flushed on shutdown: " + written + "/" + batch.size());
            }
            System.err.println("Shutdown flush timed out, spans left in queue: " + ingestionQueue.getQueueDepth());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            failedCount.addAndGet(batch.size());
            System.err.println("Shutdown flush failed: " + e.getMessage());
        }
    }

    // Writes the batch, then retries only the spans that failed. Retries happen right here, in a loop
    // capped at MAX_ATTEMPTS: failed spans are never put back into the shared queue, so this cannot
    // loop forever. No retries once shutdown has started, so the final flush stays short.
    private List<Span> saveWithRetry(List<Span> batch) {
        List<Span> failed = repository.saveAll(batch);
        for (int attempt = 1; attempt < MAX_ATTEMPTS && running && !failed.isEmpty(); attempt++) {
            try {
                Thread.sleep(RETRY_BACKOFF_MS * attempt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            failed = repository.saveAll(failed);
        }
        return failed;
    }

    // `written` spans succeeded (on any attempt); the rest of the batch failed for good.
    private void record(List<Span> batch, int written) {
        writtenCount.addAndGet(written);
        failedCount.addAndGet(batch.size() - written);
    }

    public long getWrittenCount() {
        return writtenCount.get();
    }

    public long getFailedCount() {
        return failedCount.get();
    }

    // Start before and stop after the gRPC server (higher phase = starts later, stops earlier),
    // so no new spans arrive while the final flush runs.
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 1;
    }

    @Override
    public void stop() {
        // No interrupt: the loop re-checks `running` every IDLE_WAIT_MS, then flushes and exits
        running = false;
        for (Thread t : threads) {
            try {
                t.join(JOIN_TIMEOUT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        threads.clear();
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
