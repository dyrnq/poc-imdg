package com.poc.imdg.tools;

import com.poc.imdg.api.ImdgClient;
import org.HdrHistogram.Histogram;
import org.HdrHistogram.Recorder;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.LongAdder;

/**
 * Closed-loop throughput and latency benchmark.
 *
 * <p>Each thread issues one operation at a time and records its latency, so a slow
 * operation delays the next one. That is the usual "coordinated omission" trade-off: the
 * percentiles describe what a client experiences when it waits for each answer.
 */
public final class BenchMain {

    private static final Set<String> WORKLOADS = Set.of("put", "get", "mixed", "putall", "getall");

    private BenchMain() {
    }

    public static void run(String[] argv) throws Exception {
        Args args = Args.parse(argv);
        String workload = args.get("--workload", "mixed");
        if (!WORKLOADS.contains(workload)) {
            throw new IllegalArgumentException("Unknown --workload '" + workload + "'; expected one of " + WORKLOADS);
        }
        int keyCount = args.getInt("--keys", 100_000);
        int valueSize = args.getInt("--value-size", 1024);
        int threads = args.getInt("--threads", 8);
        int warmupSeconds = args.getInt("--warmup", 20);
        int durationSeconds = args.getInt("--duration", 60);
        double readRatio = args.getDouble("--read-ratio", 0.8);
        int batch = args.getInt("--batch", 100);
        String tag = args.get("--tag", "run");
        Path out = Path.of(args.get("--out", "results"));
        // A single failed operation means the product gave up on something; in CI that
        // has to fail the job instead of being a number in the log.
        boolean strict = args.getBoolean("--strict", false);

        try (Grid grid = Grid.open(args)) {
            ImdgClient client = grid.client();
            System.out.println("Grid: " + client.describe());

            boolean needsData = workload.equals("get") || workload.equals("mixed") || workload.equals("getall");
            if (needsData) {
                System.out.printf(Locale.ROOT, "Loading %,d keys of %,d bytes...%n", keyCount, valueSize);
                populate(client, keyCount, valueSize);
            } else {
                client.clear();
            }

            List<Worker> workers = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                workers.add(new Worker(client, workload, keyCount, valueSize, readRatio, batch));
            }

            System.out.printf(Locale.ROOT, "Warm-up: %d s%n", warmupSeconds);
            runPhase(workers, warmupSeconds);
            workers.forEach(Worker::reset);

            System.out.printf(Locale.ROOT, "Measuring: %d s%n", durationSeconds);
            long start = System.nanoTime();
            runPhase(workers, durationSeconds);
            double seconds = (System.nanoTime() - start) / 1_000_000_000.0;

            Histogram latency = new Histogram(3);
            long operations = 0;
            long entries = 0;
            long errors = 0;
            for (Worker worker : workers) {
                latency.add(worker.recorder.getIntervalHistogram());
                operations += worker.operations.sum();
                entries += worker.entries.sum();
                errors += worker.errors.sum();
            }

            double operationsPerSecond = operations / seconds;
            double entriesPerSecond = entries / seconds;
            System.out.println();
            System.out.printf(Locale.ROOT, "%-11s %s, %d threads, %,d keys, %,d byte values%n",
                    "Workload", describe(workload, readRatio, batch), threads, keyCount, valueSize);
            System.out.printf(Locale.ROOT, "%-11s %,.0f ops/s (%,.0f entries/s), errors: %,d%n",
                    "Throughput", operationsPerSecond, entriesPerSecond, errors);
            System.out.printf(Locale.ROOT, "%-11s mean %,d µs | p50 %,d | p90 %,d | p99 %,d | p99.9 %,d | max %,d%n",
                    "Latency", micros(latency.getMean()), micros(latency.getValueAtPercentile(50)),
                    micros(latency.getValueAtPercentile(90)), micros(latency.getValueAtPercentile(99)),
                    micros(latency.getValueAtPercentile(99.9)), micros(latency.getMaxValue()));

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tool", "bench");
            result.put("timestamp", Instant.now().toString());
            result.put("vendor", client.vendor());
            result.put("mode", client.mode().name().toLowerCase(Locale.ROOT));
            result.put("grid", client.describe());
            result.put("workload", workload);
            result.put("readRatio", workload.equals("mixed") ? readRatio : null);
            result.put("batch", workload.equals("putall") || workload.equals("getall") ? batch : null);
            result.put("keys", keyCount);
            result.put("valueSize", valueSize);
            result.put("threads", threads);
            result.put("warmupSeconds", warmupSeconds);
            result.put("durationSeconds", durationSeconds);
            result.put("operations", operations);
            result.put("errors", errors);
            result.put("opsPerSecond", operationsPerSecond);
            result.put("entriesPerSecond", entriesPerSecond);
            result.put("meanMicros", micros(latency.getMean()));
            result.put("p50Micros", micros(latency.getValueAtPercentile(50)));
            result.put("p90Micros", micros(latency.getValueAtPercentile(90)));
            result.put("p99Micros", micros(latency.getValueAtPercentile(99)));
            result.put("p999Micros", micros(latency.getValueAtPercentile(99.9)));
            result.put("maxMicros", micros(latency.getMaxValue()));
            Path file = Results.write(out, "bench-" + client.vendor() + "-" + result.get("mode") + "-"
                    + workload + "-" + tag + ".json", result);
            System.out.println("Result: " + file);

            if (strict && errors > 0) {
                throw new IllegalStateException("The benchmark saw " + errors + " failed operations");
            }
        }
    }

    private static String describe(String workload, double readRatio, int batch) {
        return switch (workload) {
            case "mixed" -> String.format(Locale.ROOT, "mixed (%.0f%% get / %.0f%% put)",
                    readRatio * 100, (1 - readRatio) * 100);
            case "putall", "getall" -> workload + " (batches of " + batch + ")";
            default -> workload;
        };
    }

    private static long micros(double nanos) {
        return Math.round(nanos / 1_000.0);
    }

    private static void populate(ImdgClient client, int keyCount, int valueSize) {
        byte[] payload = new byte[valueSize];
        new Random(42).nextBytes(payload);
        for (int start = 0; start < keyCount; start += 1_000) {
            Map<String, byte[]> entries = new LinkedHashMap<>();
            for (int i = start; i < Math.min(keyCount, start + 1_000); i++) {
                entries.put("key-" + i, payload);
            }
            client.putAll(entries);
        }
    }

    private static void runPhase(List<Worker> workers, int seconds) throws InterruptedException {
        long stopAt = System.nanoTime() + seconds * 1_000_000_000L;
        List<Thread> threads = new ArrayList<>();
        for (Worker worker : workers) {
            worker.stopAtNanos = stopAt;
            Thread thread = new Thread(worker, "bench-worker");
            threads.add(thread);
        }
        threads.forEach(Thread::start);
        for (Thread thread : threads) {
            thread.join();
        }
    }

    private static final class Worker implements Runnable {

        private final ImdgClient client;
        private final String workload;
        private final int keyCount;
        private final double readRatio;
        private final int batch;
        private final byte[] payload;
        private final SplittableRandom random = new SplittableRandom();
        private final Recorder recorder = new Recorder(3);
        private final LongAdder operations = new LongAdder();
        private final LongAdder entries = new LongAdder();
        private final LongAdder errors = new LongAdder();

        private volatile long stopAtNanos;

        Worker(ImdgClient client, String workload, int keyCount, int valueSize, double readRatio, int batch) {
            this.client = client;
            this.workload = workload;
            this.keyCount = keyCount;
            this.readRatio = readRatio;
            this.batch = batch;
            this.payload = new byte[valueSize];
            random.nextBytes(payload);
        }

        void reset() {
            recorder.reset();
            operations.reset();
            entries.reset();
            errors.reset();
        }

        @Override
        public void run() {
            while (System.nanoTime() < stopAtNanos) {
                long start = System.nanoTime();
                int count = 1;
                try {
                    switch (workload) {
                        case "put" -> client.put(key(), payload);
                        case "get" -> client.get(key());
                        case "mixed" -> {
                            if (random.nextDouble() < readRatio) {
                                client.get(key());
                            } else {
                                client.put(key(), payload);
                            }
                        }
                        case "putall" -> {
                            Map<String, byte[]> batchEntries = new LinkedHashMap<>(batch * 2);
                            for (int i = 0; i < batch; i++) {
                                batchEntries.put(key(), payload);
                            }
                            client.putAll(batchEntries);
                            count = batch;
                        }
                        case "getall" -> {
                            Set<String> keys = new HashSet<>(batch * 2);
                            for (int i = 0; i < batch; i++) {
                                keys.add(key());
                            }
                            client.getAll(keys);
                            count = batch;
                        }
                        default -> throw new IllegalStateException("Unhandled workload " + workload);
                    }
                    recorder.recordValue(System.nanoTime() - start);
                    operations.increment();
                    entries.add(count);
                } catch (RuntimeException e) {
                    errors.increment();
                }
            }
        }

        private String key() {
            return "key-" + random.nextInt(keyCount);
        }
    }
}
