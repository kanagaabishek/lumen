package com.lumen.server.integration;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

import com.lumen.server.storage.CassandraSpanRepository;
import com.datastax.oss.driver.api.core.CqlSession;
import com.lumen.server.domain.Span;

public class CassandraSpanRepositoryIT {

    private CqlSession session;
    private CassandraSpanRepository repository;

    @BeforeEach
    public void setup() {
        session = CqlSession.builder()
            .withLocalDatacenter("datacenter1")
            .build();
        repository = new CassandraSpanRepository(session);
    }

    @Test
    public void testSaveAndFindByTraceId() {
        Span span = new Span("test-span-id", "test-trace-id", null, "test-service", "test-operation", System.nanoTime(), System.nanoTime() + 1_000_000,null,false);

        repository.save(span);

        var spans = repository.findByTraceId("test-trace-id");
        assertNotNull(spans);
        assertEquals(1, spans.size());
        assertEquals("test-span-id", spans.get(0).getSpanId());
        assertEquals("test-service", spans.get(0).getServiceName());
    }

    @Test
    public void testSaveAll() {
        String traceId = "save-all-trace-" + System.nanoTime();
        long now = System.nanoTime();
        List<Span> batch = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            String parent = i == 0 ? null : "span-0";
            // Span constructor order is (spanId, traceId, ...)
            batch.add(new Span("span-" + i, traceId, parent,"save-all-service", "op", now + i, now + i + 1_000_000, null, false));
        }

        assertTrue(repository.saveAll(batch).isEmpty(), "no span should have failed");
        assertEquals(500, repository.findByTraceId(traceId).size());
        assertTrue(repository.findAllServices().contains("save-all-service"));
    }
}
