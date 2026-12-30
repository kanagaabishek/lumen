package com.lumen.server.storage;

import com.lumen.server.domain.Span;
import com.lumen.server.domain.TraceSummary;

import java.util.List;

public interface SpanRepository {
    
    void save(Span span);

    /** Saves all spans; one failing span does not stop the others. Returns how many succeeded. */
    default int saveAll(List<Span> spans) {
        int ok = 0;
        for (Span span : spans) {
            try {
                save(span);
                ok++;
            } catch (Exception e) {
                System.err.println("Span write failed: " + e.getMessage());
            }
        }
        return ok;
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
