package com.example.processcpuusage;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Service;

@Service
public class CpuLoadService {

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger requestedWorkers = new AtomicInteger(0);
    private final AtomicInteger activeWorkers = new AtomicInteger(0);

    private ExecutorService executorService = newExecutorService();

    public synchronized LoadStatus start(int threads) {
        if (threads < 1) {
            throw new IllegalArgumentException("threads must be greater than zero");
        }

        stop();
        requestedWorkers.set(threads);
        running.set(true);
        executorService = newExecutorService();

        for (int i = 0; i < threads; i++) {
            executorService.submit(this::burnCpu);
        }

        return currentStatus();
    }

    public synchronized LoadStatus stop() {
        running.set(false);
        requestedWorkers.set(0);
        shutdownQuietly();
        activeWorkers.set(0);
        executorService = newExecutorService();
        return currentStatus();
    }

    public LoadStatus currentStatus() {
        return new LoadStatus(running.get(), requestedWorkers.get(), activeWorkers.get());
    }

    @PreDestroy
    public void destroy() {
        stop();
    }

    private void burnCpu() {
        activeWorkers.incrementAndGet();
        long value = System.nanoTime();

        try {
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                value ^= value << 13;
                value ^= value >>> 7;
                value ^= value << 17;

                if ((value & 1023L) == 0L) {
                    Thread.onSpinWait();
                }
            }
        } finally {
            activeWorkers.decrementAndGet();
        }
    }

    private ExecutorService newExecutorService() {
        ThreadFactory factory = Thread.ofPlatform()
                .name("cpu-burner-", 0)
                .daemon(true)
                .factory();
        return Executors.newCachedThreadPool(factory);
    }

    private void shutdownQuietly() {
        executorService.shutdownNow();

        try {
            if (!executorService.awaitTermination(2, TimeUnit.SECONDS)) {
                throw new IllegalStateException("CPU load workers did not terminate in time");
            }
        } catch (InterruptedException interruptedException) {
            Thread.currentThread().interrupt();
        } catch (IllegalStateException ignored) {
            // The workers are daemons, so a slow shutdown should not block the demo.
        }
    }

    public record LoadStatus(boolean running, int requestedWorkers, int activeWorkers) {
    }
}
