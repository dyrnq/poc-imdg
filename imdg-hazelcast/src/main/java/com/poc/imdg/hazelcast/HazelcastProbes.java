package com.poc.imdg.hazelcast;

import com.hazelcast.config.Config;
import com.hazelcast.core.Hazelcast;
import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.cp.IAtomicLong;
import com.hazelcast.cp.lock.FencedLock;
import com.hazelcast.flakeidgen.FlakeIdGenerator;
import com.hazelcast.map.IMap;
import com.hazelcast.nearcache.NearCacheStats;
import com.hazelcast.sql.SqlResult;
import com.hazelcast.transaction.TransactionContext;
import com.hazelcast.transaction.TransactionalMap;
import com.poc.imdg.api.EnterpriseFeatureException;
import com.poc.imdg.api.Expiry;
import com.poc.imdg.api.FeatureProbe;
import com.poc.imdg.api.People;
import com.poc.imdg.api.Person;
import com.poc.imdg.api.ProbeContext;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Hazelcast-specific capability checks. */
public final class HazelcastProbes {

    private HazelcastProbes() {
    }

    public static List<FeatureProbe> all() {
        return List.of(cpFencedLock(), cpAtomicLong(), sql(), transaction(), nearCache(), expiration(),
                entryProcessor(), flakeIdGenerator(), persistence());
    }

    private static FeatureProbe cpAtomicLong() {
        return FeatureProbe.of("cp-atomic-long", "CP subsystem AtomicLong: linearizable counter",
                ctx -> {
                    IAtomicLong counter = ctx.nativeHandle(HazelcastInstance.class).getCPSubsystem()
                            .getAtomicLong("probe-cp-long-" + UUID.randomUUID());
                    counter.incrementAndGet();
                    return "value " + counter.get();
                });
    }

    private static FeatureProbe cpFencedLock() {
        return FeatureProbe.of("cp-fenced-lock",
                "CP subsystem FencedLock: linearizable lock that hands out a fencing token",
                ctx -> {
                    FencedLock lock = ctx.nativeHandle(HazelcastInstance.class).getCPSubsystem()
                            .getLock("probe-cp-" + UUID.randomUUID());
                    lock.lock();
                    try {
                        long fence = lock.getFence();
                        if (fence <= 0) {
                            throw new IllegalStateException("no fencing token was issued");
                        }
                        AtomicBoolean secondThreadGotIt = new AtomicBoolean(true);
                        Thread contender = new Thread(
                                () -> secondThreadGotIt.set(lock.tryLock(200, TimeUnit.MILLISECONDS)));
                        contender.start();
                        contender.join();
                        if (secondThreadGotIt.get()) {
                            throw new IllegalStateException("the lock was granted to two threads at once");
                        }
                        return "held exclusively, fence=" + fence
                                + " (unsafe mode: CP members need an Enterprise license)";
                    } finally {
                        lock.unlock();
                    }
                });
    }

    private static FeatureProbe sql() {
        return FeatureProbe.of("sql", "SQL SELECT with a WHERE clause over the POJO map",
                ctx -> {
                    int expected = People.seed(ctx.client(), 100);
                    HazelcastInstance hz = ctx.nativeHandle(HazelcastInstance.class);
                    String map = ctx.options().objectCacheName();
                    // 5.7 does not resolve an IMap by its name; the mapping has to be declared.
                    try (SqlResult ignored = hz.getSql().execute(
                            "CREATE OR REPLACE EXTERNAL MAPPING \"" + map + "\" EXTERNAL NAME \"" + map + "\""
                                    + " TYPE \"IMap\" OPTIONS ('keyFormat'='java',"
                                    + " 'keyJavaClass'='java.lang.String', 'valueFormat'='java',"
                                    + " 'valueJavaClass'='" + Person.class.getName() + "')")) {
                        // The statement returns an update count; closing it is all there is to do.
                    }
                    String query = "SELECT id FROM \"" + map + "\" WHERE city = ?";
                    try (SqlResult result = hz.getSql().execute(query, People.BEIJING)) {
                        long rows = result.stream().count();
                        if (rows != expected) {
                            throw new IllegalStateException("expected " + expected + " rows, got " + rows);
                        }
                        return rows + "/" + expected + " rows";
                    }
                });
    }

    private static FeatureProbe transaction() {
        return FeatureProbe.of("transaction", "Transaction: commit persists both entries, rollback discards",
                ctx -> {
                    HazelcastInstance hz = ctx.nativeHandle(HazelcastInstance.class);
                    String cache = ctx.options().cacheName();
                    String first = "tx-1-" + UUID.randomUUID();
                    String second = "tx-2-" + UUID.randomUUID();
                    byte[] a = bytes("a");
                    byte[] b = bytes("b");
                    try {
                        TransactionContext commit = hz.newTransactionContext();
                        commit.beginTransaction();
                        try {
                            TransactionalMap<String, byte[]> map = commit.getMap(cache);
                            map.put(first, a);
                            map.put(second, b);
                            commit.commitTransaction();
                        } catch (Exception e) {
                            commit.rollbackTransaction();
                            throw e;
                        }

                        TransactionContext rollback = hz.newTransactionContext();
                        rollback.beginTransaction();
                        rollback.getMap(cache).put(first, bytes("c"));
                        rollback.rollbackTransaction();

                        if (!Arrays.equals(ctx.client().get(first), a) || !Arrays.equals(ctx.client().get(second), b)) {
                            throw new IllegalStateException("committed entries were lost or the rollback leaked");
                        }
                        return "commit persisted, rollback discarded";
                    } finally {
                        ctx.client().remove(first);
                        ctx.client().remove(second);
                    }
                });
    }

    private static FeatureProbe nearCache() {
        return FeatureProbe.of("near-cache", "Near cache answers a repeated get without a partition round trip",
                ctx -> {
                    if (!ctx.options().nearCache()) {
                        throw new UnsupportedOperationException("run with --near-cache to enable it");
                    }
                    IMap<String, byte[]> map = ctx.nativeHandle(HazelcastInstance.class)
                            .getMap(ctx.options().cacheName());
                    NearCacheStats stats = map.getLocalMapStats().getNearCacheStats();
                    if (stats == null) {
                        throw new IllegalStateException("no near cache is configured on this instance");
                    }
                    // A near cache only serves a read whose key belongs to another member, so
                    // a single random key would fail a third of the time. Try several keys
                    // and ask whether the near cache served any read at all.
                    long hitsBefore = stats.getHits();
                    int keys = 20;
                    for (int i = 0; i < keys; i++) {
                        String key = "near-" + UUID.randomUUID();
                        map.put(key, new byte[]{1});
                        try {
                            map.get(key);
                            map.get(key);
                            map.get(key);
                        } finally {
                            map.remove(key);
                        }
                    }
                    NearCacheStats after = map.getLocalMapStats().getNearCacheStats();
                    long hits = after.getHits() - hitsBefore;
                    if (hits <= 0) {
                        throw new IllegalStateException("the near cache served none of " + keys
                                + " keys (hits=" + after.getHits() + ", misses=" + after.getMisses() + ")");
                    }
                    return hits + " reads served from the near cache";
                });
    }

    private static FeatureProbe expiration() {
        return FeatureProbe.of("expiration", "Entry with a 1 s time-to-live disappears (reports how long it took)",
                ctx -> {
                    IMap<String, byte[]> map = ctx.nativeHandle(HazelcastInstance.class)
                            .getMap(ctx.options().cacheName());
                    String key = "ttl-" + UUID.randomUUID();
                    long start = System.nanoTime();
                    map.put(key, new byte[]{1}, 1, TimeUnit.SECONDS);
                    return Expiry.awaitGone(map::get, key, start);
                });
    }

    private static FeatureProbe entryProcessor() {
        return FeatureProbe.of("entry-processor", "Atomic server-side increment on one key from 8 threads",
                ctx -> {
                    IMap<String, byte[]> map = ctx.nativeHandle(HazelcastInstance.class)
                            .getMap(ctx.options().cacheName());
                    String key = "ep-" + UUID.randomUUID();
                    int threads = 8;
                    int perThread = 1_000;
                    map.put(key, new byte[Long.BYTES]);
                    try {
                        runConcurrently(threads, () -> {
                            for (int i = 0; i < perThread; i++) {
                                map.executeOnKey(key, new LongAdderEntryProcessor(1));
                            }
                        });
                        long result = ByteBuffer.wrap(map.get(key)).getLong();
                        long expected = (long) threads * perThread;
                        if (result != expected) {
                            throw new IllegalStateException("lost updates: " + result + " of " + expected);
                        }
                        return result + "/" + expected + " increments";
                    } finally {
                        map.remove(key);
                    }
                });
    }

    private static FeatureProbe flakeIdGenerator() {
        return FeatureProbe.of("id-generator", "FlakeIdGenerator produces unique ids without a round trip",
                ctx -> {
                    FlakeIdGenerator generator = ctx.nativeHandle(HazelcastInstance.class)
                            .getFlakeIdGenerator("probe-flake-" + UUID.randomUUID());
                    Set<Long> ids = new HashSet<>();
                    for (int i = 0; i < 10_000; i++) {
                        ids.add(generator.newId());
                    }
                    if (ids.size() != 10_000) {
                        throw new IllegalStateException("only " + ids.size() + " distinct ids out of 10000");
                    }
                    return "10000/10000 distinct ids";
                });
    }

    private static FeatureProbe persistence() {
        return FeatureProbe.of("persistence",
                "Single member with a file store keeps its entries across a full restart",
                ctx -> {
                    Path directory = Files.createTempDirectory("poc-hazelcast-persist");
                    try {
                        Config config = new Config();
                        config.setClusterName("poc-persist-" + UUID.randomUUID());
                        config.setProperty("hazelcast.logging.type", "slf4j");
                        config.setProperty("hazelcast.phone.home.enabled", "false");
                        config.getNetworkConfig().setPort(5901).setPortAutoIncrement(true);
                        config.getNetworkConfig().getJoin().getMulticastConfig().setEnabled(false);
                        config.getNetworkConfig().getJoin().getTcpIpConfig().setEnabled(true);
                        config.getPersistenceConfig().setEnabled(true).setBaseDir(directory.toFile());
                        try {
                            HazelcastInstance hz = Hazelcast.newHazelcastInstance(config);
                            hz.shutdown();
                        } catch (RuntimeException e) {
                            String message = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
                            if (message.contains("enterprise") || message.contains("licensed")) {
                                throw new EnterpriseFeatureException(e.getMessage());
                            }
                            throw e;
                        }
                        throw new IllegalStateException("persistence started, which the open-source edition should not allow");
                    } finally {
                        deleteRecursively(directory);
                    }
                });
    }

    static void runConcurrently(int threads, Runnable body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                tasks.add(() -> {
                    body.run();
                    return null;
                });
            }
            for (Future<Void> future : pool.invokeAll(tasks)) {
                future.get();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void deleteRecursively(Path directory) {
        try (var paths = Files.walk(directory)) {
            paths.sorted((left, right) -> right.compareTo(left)).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                    // Best effort clean-up of a temporary directory.
                }
            });
        } catch (Exception ignored) {
            // Best effort clean-up of a temporary directory.
        }
    }
}
