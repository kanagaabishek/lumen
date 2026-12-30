package com.lumen.server.ingestion;

import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import com.lumen.server.domain.Span;
import com.lumen.server.storage.SpanRepository;

@Component
public class SpanBatchWriter implements SmartLifecycle {

    private static final int BATCH_SIZE = 500;
    private static final long IDLE_SLEEP_MS = 50;
    private static final long JOIN_TIMEOUT_MS = 2000;

    private final SpanIngestionQueue ingestionQueue;
    private final SpanRepository repository;
    private final int writerThreads;
    private final List<Thread> threads = new ArrayList<>();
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
            try {
                List<Span> batch = ingestionQueue.drain(BATCH_SIZE);

                if (batch.isEmpty()) {
                    // Only wait when there is nothing to write
                    Thread.sleep(IDLE_SLEEP_MS);
                    continue;
                }

                // saveAll isolates failures per span, so one bad span does not lose the rest
                int written = repository.saveAll(batch);
                System.out.println("Wrote batch of: " + written + "/" + batch.size());

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                // Never let the writer thread die; pause briefly so a down database doesn't cause a hot loop
                System.err.println("Batch write failed: " + e.getMessage());
                try {
                    Thread.sleep(IDLE_SLEEP_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    @Override
    public void stop() {
        running = false;
        for (Thread t : threads) {
            t.interrupt();
        }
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
