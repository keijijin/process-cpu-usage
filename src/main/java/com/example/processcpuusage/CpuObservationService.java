package com.example.processcpuusage;

import com.sun.management.OperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class CpuObservationService {

    private final OperatingSystemMXBean operatingSystemMXBean =
            (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

    public Map<String, Object> snapshot() {
        Map<String, Object> response = new LinkedHashMap<>();
        double processCpuLoad = operatingSystemMXBean.getProcessCpuLoad();
        double systemCpuLoad = operatingSystemMXBean.getCpuLoad();

        response.put("capturedAt", Instant.now().toString());
        response.put("availableProcessors", operatingSystemMXBean.getAvailableProcessors());
        response.put("processCpuLoadRaw", processCpuLoad);
        response.put("processCpuUsagePercent", asPercent(processCpuLoad));
        response.put("systemCpuLoadRaw", systemCpuLoad);
        response.put("systemCpuUsagePercent", asPercent(systemCpuLoad));
        response.put("systemLoadAverage", operatingSystemMXBean.getSystemLoadAverage());
        response.put("note", "Micrometer process.cpu.usage / Prometheus process_cpu_usage uses the same JVM-level process CPU load.");
        return response;
    }

    private double asPercent(double value) {
        if (value < 0) {
            return value;
        }

        return BigDecimal.valueOf(value * 100.0)
                .setScale(2, RoundingMode.HALF_UP)
                .doubleValue();
    }
}
