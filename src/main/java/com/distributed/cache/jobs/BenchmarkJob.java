package com.distributed.cache.jobs;

import com.distributed.cache.grpc.GetResponse;
import com.distributed.cache.grpc.ReadMode;
import com.distributed.cache.raft.client.CacheClient;
import com.distributed.cache.raft.config.NodeConfiguration;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Batch job: replay a read/write workload against the cluster and record latency.
 *
 * Each worker owns its own keys (prefixed with a per-run id), so after the run every key's final value is known;
 * the job then reads every key back with STRONG reads and fails if anything is lost.
 *
 * Env: CLUSTER_MEMBERS, OPS (total, default 5000), CONCURRENCY (8), READ_RATIO (0.8),
 *      KEYS_PER_WORKER (100), READ_MODE (STRONG|LEASE|EVENTUAL|MIXED, default MIXED),
 *      RESULTS_DIR (default /results).
 */
public class BenchmarkJob {

    public static void main(String[] args) throws Exception {
        Map<String, String> env = System.getenv();
        List<String> addresses = new ArrayList<>(NodeConfiguration.parseMembers(env.get("CLUSTER_MEMBERS")).values());
        int ops = Integer.parseInt(env.getOrDefault("OPS", "5000"));
        int concurrency = Integer.parseInt(env.getOrDefault("CONCURRENCY", "8"));
        double readRatio = Double.parseDouble(env.getOrDefault("READ_RATIO", "0.8"));
        int keysPerWorker = Integer.parseInt(env.getOrDefault("KEYS_PER_WORKER", "100"));
        String readMode = env.getOrDefault("READ_MODE", "MIXED").toUpperCase();
        File resultsDir = new File(env.getOrDefault("RESULTS_DIR", "/results"));

        Map<String, List<Long>> latencies = new ConcurrentHashMap<>();
        Map<String, String> lastWritten = new ConcurrentHashMap<>();
        AtomicInteger errors = new AtomicInteger();
        int opsPerWorker = ops / concurrency;
        // unique per run, so concurrent benchmark jobs never write each other's keys
        String runId = Long.toString(System.nanoTime() & 0xffffff, 36);

        System.out.printf("Benchmark: %d ops, %d workers, %.0f%% reads (%s), %d nodes%n",
                opsPerWorker * concurrency, concurrency, readRatio * 100, readMode, addresses.size());

        long start = System.nanoTime();
        List<Thread> workers = new ArrayList<>();
        for (int w = 0; w < concurrency; w++) {
            int id = w;
            List<String> rotated = new ArrayList<>(addresses);
            Collections.rotate(rotated, -id); // spread entry points across nodes
            workers.add(new Thread(() -> {
                Map<String, List<Long>> local = new HashMap<>();
                try (CacheClient client = new CacheClient(rotated)) {
                    ThreadLocalRandom rnd = ThreadLocalRandom.current();
                    for (int i = 0; i < opsPerWorker; i++) {
                        String key = "bench-" + runId + "-" + id + "-" + rnd.nextInt(keysPerWorker);
                        try {
                            long t0 = System.nanoTime();
                            String op;
                            if (rnd.nextDouble() < readRatio) {
                                ReadMode mode = readMode.equals("MIXED")
                                        ? ReadMode.forNumber(i % 3) : ReadMode.valueOf(readMode);
                                client.get(key, mode);
                                op = "get-" + mode.name();
                            } else {
                                String value = "v" + i;
                                client.put(key, value);
                                lastWritten.put(key, value);
                                op = "put";
                            }
                            local.computeIfAbsent(op, k -> new ArrayList<>()).add(System.nanoTime() - t0);
                        } catch (Exception e) {
                            errors.incrementAndGet();
                        }
                    }
                }
                local.forEach((op, list) -> latencies.computeIfAbsent(op, k -> Collections.synchronizedList(new ArrayList<>())).addAll(list));
            }));
        }
        workers.forEach(Thread::start);
        for (Thread t : workers) {
            t.join();
        }
        double seconds = (System.nanoTime() - start) / 1e9;

        // Verify: every key holds the last value its owner wrote
        int lost = 0;
        try (CacheClient client = new CacheClient(addresses)) {
            for (Map.Entry<String, String> e : lastWritten.entrySet()) {
                GetResponse r = client.get(e.getKey(), ReadMode.STRONG);
                if (!r.getFound() || !r.getValue().equals(e.getValue())) {
                    lost++;
                }
            }
        }

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("timestamp", System.currentTimeMillis());
        report.put("runId", runId);
        report.put("nodes", addresses.size());
        report.put("concurrency", concurrency);
        report.put("readRatio", readRatio);
        report.put("readMode", readMode);
        report.put("durationSeconds", round(seconds));
        int total = latencies.values().stream().mapToInt(List::size).sum();
        report.put("totalOps", total);
        report.put("throughputOpsPerSec", round(total / seconds));
        report.put("errors", errors.get());
        report.put("keysVerified", lastWritten.size());
        report.put("keysLost", lost);

        Map<String, Object> perOp = new LinkedHashMap<>();
        System.out.printf("%n%-14s %8s %9s %9s %9s %9s %9s%n", "operation", "count", "mean ms", "p50 ms", "p95 ms", "p99 ms", "max ms");
        for (String op : new java.util.TreeSet<>(latencies.keySet())) {
            long[] sorted = latencies.get(op).stream().mapToLong(Long::longValue).sorted().toArray();
            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("count", sorted.length);
            stats.put("meanMs", round(Arrays.stream(sorted).average().orElse(0) / 1e6));
            stats.put("p50Ms", pct(sorted, 50));
            stats.put("p95Ms", pct(sorted, 95));
            stats.put("p99Ms", pct(sorted, 99));
            stats.put("maxMs", round(sorted[sorted.length - 1] / 1e6));
            perOp.put(op, stats);
            System.out.printf("%-14s %8d %9.2f %9.2f %9.2f %9.2f %9.2f%n", op, sorted.length,
                    stats.get("meanMs"), stats.get("p50Ms"), stats.get("p95Ms"), stats.get("p99Ms"), stats.get("maxMs"));
        }
        report.put("latency", perOp);
        System.out.printf("%nthroughput %.1f ops/s over %.1fs, errors=%d, keys verified=%d, lost=%d%n",
                total / seconds, seconds, errors.get(), lastWritten.size(), lost);

        resultsDir.mkdirs();
        File out = new File(resultsDir, "benchmark-" + System.currentTimeMillis() + ".json");
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(out, report);
        System.out.println("Results written to " + out);

        System.exit(lost == 0 && errors.get() == 0 ? 0 : 1);
    }

    private static double pct(long[] sorted, int p) {
        int idx = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        return round(sorted[Math.max(0, idx)] / 1e6);
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
