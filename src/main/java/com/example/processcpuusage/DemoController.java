package com.example.processcpuusage;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DemoController {

    private final CpuLoadService cpuLoadService;
    private final CpuObservationService cpuObservationService;

    public DemoController(CpuLoadService cpuLoadService, CpuObservationService cpuObservationService) {
        this.cpuLoadService = cpuLoadService;
        this.cpuObservationService = cpuObservationService;
    }

    @GetMapping("/")
    public Map<String, Object> index() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("message", "Use /load/jvm/start?threads=4, /load/jvm/stop, /actuator/prometheus and /diagnostics");
        response.put("loadStatus", cpuLoadService.currentStatus());
        response.put("observation", cpuObservationService.snapshot());
        return response;
    }

    @GetMapping("/diagnostics")
    public Map<String, Object> diagnostics() {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("loadStatus", cpuLoadService.currentStatus());
        response.put("observation", cpuObservationService.snapshot());
        return response;
    }

    @PostMapping("/load/jvm/start")
    public CpuLoadService.LoadStatus startJvmLoad(@RequestParam(defaultValue = "4") int threads) {
        return cpuLoadService.start(threads);
    }

    @PostMapping("/load/jvm/stop")
    public CpuLoadService.LoadStatus stopJvmLoad() {
        return cpuLoadService.stop();
    }
}
