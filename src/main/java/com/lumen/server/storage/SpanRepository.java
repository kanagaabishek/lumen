package com.lumen.server.storage;

import com.lumen.server.domain.Span;
import com.lumen.server.domain.TraceSummary;

import java.util.ArrayList;
import java.util.List;

public interface SpanRepository {
    
    void save(Span span);

    /** Saves all spans; one failing span does not stop the others. Returns the spans that failed (empty = all saved). */
    default List<Span> saveAll(List<Span> spans) {
        List<Span> failed = new ArrayList<>();
        for (Span span : spans) {
            try {
                save(span);
            } catch (Exception e) {
                System.err.println("Span write failed: " + e.getMessage());
                failed.add(span);
            }
        }
        return failed;
    }

    List<Span> findByTraceId(String traceId);

    List<TraceSummary> findByServiceAndTimeWindow(
        String serviceName,
        long fromMs,
        long toMs
    );

    void saveService(String serviceName, long timestampMs);
    List<String> findAllServices();
}
