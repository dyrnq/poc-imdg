package com.poc.imdg.infinispan;

import com.poc.imdg.api.Expiry;
import com.poc.imdg.api.FeatureProbe;
import com.poc.imdg.api.Mode;
import org.infinispan.AdvancedCache;
import org.infinispan.Cache;
import org.infinispan.client.hotrod.RemoteCache;
import org.infinispan.client.hotrod.RemoteCacheManager;
import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.configuration.cache.ConfigurationBuilder;
import org.infinispan.configuration.cache.TransactionMode;
import org.infinispan.configuration.global.GlobalConfigurationBuilder;
import org.infinispan.manager.DefaultCacheManager;
import org.infinispan.manager.EmbeddedCacheManager;
import org.infinispan.transaction.LockingMode;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Infinispan-specific capability checks. */
public final class InfinispanProbes {

    private InfinispanProbes() {
    }

    public static List<FeatureProbe> all() {
        return List.of(transaction(), nearCache(), expiration(), entryProcessor(), casByVersion(), persistence());
    }

    /**
     * The compare-and-set primitive of Hot Rod. It is the alternative to remove(key, value),
     * which the 16.3.3 client compares by identity and therefore never matches a byte[].
     */
    private static FeatureProbe casByVersion() {
        return FeatureProbe.of("cas-by-version", "replace and remove succeed only with the entry's current version",
                ctx -> {
                    if (ctx.client().mode() != Mode.CLIENT) {
                        throw new UnsupportedOperationException("only the Hot Rod client has entry versions");
                    }
                    RemoteCache<String, byte[]> cache = ctx.nativeHandle(RemoteCacheManager.class)
                            .getCache(ctx.options().cacheName());
                    String key = "cas-" + UUID.randomUUID();
                    byte[] first = {1};
                    byte[] second = {2};
                    cache.put(key, first);
                    try {
                        long version = cache.getWithMetadata(key).getVersion();
                        if (!cache.replaceWithVersion(key, second, version)) {
                            throw new IllegalStateException("replace with the current version was rejected");
                        }
                        if (cache.replaceWithVersion(key, first, version)) {
                            throw new IllegalStateException("replace with a stale version was accepted");
                        }
                        if (!Arrays.equals(cache.get(key), second)) {
                            throw new IllegalStateException("the stale replace changed the value");
                        }
                        long current = cache.getWithMetadata(key).getVersion();
                        if (!cache.removeWithVersion(key, current)) {
                            throw new IllegalStateException("remove with the current version was rejected");
                        }
                        if (cache.containsKey(key)) {
                            throw new IllegalStateException("the entry survived removeWithVersion");
                        }
                        return "version " + version + " accepted, stale version rejected";
                    } finally {
                        cache.remove(key);
                    }
                });
    }

    private static FeatureProbe transaction() {
        return FeatureProbe.of("transaction", "Pessimistic transaction: commit persists both entries, rollback discards",
                ctx -> {
                    if (ctx.client().mode() != Mode.EMBEDDED) {
                        throw new UnsupportedOperationException("Hot Rod has no client transaction API");
                    }
                    EmbeddedCacheManager manager = ctx.nativeHandle(EmbeddedCacheManager.class);
                    String name = "poc-tx-probe";
                    ConfigurationBuilder builder = new ConfigurationBuilder();
                    builder.clustering().cacheMode(CacheMode.DIST_SYNC).hash().numOwners(2);
                    builder.transaction().mode(TransactionMode.NON_XA).lockingMode(LockingMode.PESSIMISTIC);
                    manager.defineConfiguration(name, builder.build());
                    try {
                        Cache<String, byte[]> cache = manager.getCache(name);
                        var transactionManager = cache.getAdvancedCache().getTransactionManager();
                        String first = "tx-1-" + UUID.randomUUID();
                        String second = "tx-2-" + UUID.randomUUID();
                        byte[] a = {1};
                        byte[] b = {2};

                        transactionManager.begin();
                        cache.put(first, a);
                        cache.put(second, b);
                        transactionManager.commit();

                        transactionManager.begin();
                        cache.put(first, new byte[]{3});
                        transactionManager.rollback();

                        if (!Arrays.equals(cache.get(first), a) || !Arrays.equals(cache.get(second), b)) {
                            throw new IllegalStateException("committed entries were lost or the rollback leaked");
                        }
                        return "commit persisted, rollback discarded";
                    } finally {
                        manager.stopCache(name);
                        manager.undefineConfiguration(name);
                    }
                });
    }

    /**
     * Infinispan 16 exposes no near-cache statistics on {@code RemoteCache}, so this compares
     * the time of a get that hits the server with a get that is served from the near cache.
     */
    private static FeatureProbe nearCache() {
        return FeatureProbe.of("near-cache", "Near cache answers a repeated get without a server round trip",
                ctx -> {
                    if (ctx.client().mode() != Mode.CLIENT) {
                        throw new UnsupportedOperationException("Infinispan 16 has no near cache for embedded caches");
                    }
                    if (!ctx.options().nearCache()) {
                        throw new UnsupportedOperationException("run with --near-cache to enable it");
                    }
                    RemoteCache<String, byte[]> cache = ctx.nativeHandle(RemoteCacheManager.class)
                            .getCache(ctx.options().cacheName());
                    String key = "near-" + UUID.randomUUID();
                    // Large enough that a server round trip costs far more than a local lookup.
                    byte[] payload = new byte[1 << 20];
                    cache.put(key, payload);
                    try {
                        long first = timedGet(cache, key);
                        long second = timedGet(cache, key);
                        if (second >= first) {
                            throw new IllegalStateException("the second get (" + second / 1_000
                                    + " µs) was not faster than the first (" + first / 1_000 + " µs)");
                        }
                        return "first get " + first / 1_000 + " µs, second get " + second / 1_000 + " µs";
                    } finally {
                        cache.remove(key);
                    }
                });
    }

    private static long timedGet(RemoteCache<String, byte[]> cache, String key) {
        long start = System.nanoTime();
        cache.get(key);
        return System.nanoTime() - start;
    }

    private static FeatureProbe expiration() {
        return FeatureProbe.of("expiration", "Entry with a 1 s time-to-live disappears (reports how long it took)",
                ctx -> {
                    String key = "ttl-" + UUID.randomUUID();
                    byte[] value = {1};
                    long start = System.nanoTime();
                    if (ctx.client().mode() == Mode.EMBEDDED) {
                        Cache<String, byte[]> cache = ctx.nativeHandle(EmbeddedCacheManager.class)
                                .getCache(ctx.options().cacheName());
                        cache.put(key, value, 1, TimeUnit.SECONDS);
                        return Expiry.awaitGone(cache::get, key, start);
                    }
                    RemoteCache<String, byte[]> cache = ctx.nativeHandle(RemoteCacheManager.class)
                            .getCache(ctx.options().cacheName());
                    cache.put(key, value, 1, TimeUnit.SECONDS);
                    return Expiry.awaitGone(cache::get, key, start);
                });
    }

    private static FeatureProbe entryProcessor() {
        return FeatureProbe.of("entry-processor", "Atomic server-side increment on one key from 8 threads",
                ctx -> {
                    if (ctx.client().mode() != Mode.EMBEDDED) {
                        throw new UnsupportedOperationException(
                                "Hot Rod has no entry processor; server-side compute needs a deployed task");
                    }
                    AdvancedCache<String, byte[]> cache = ctx.nativeHandle(EmbeddedCacheManager.class)
                            .<String, byte[]>getCache(ctx.options().cacheName()).getAdvancedCache();
                    String key = "ep-" + UUID.randomUUID();
                    int threads = 8;
                    int perThread = 1_000;
                    cache.put(key, new byte[Long.BYTES]);
                    try {
                        runConcurrently(threads, () -> {
                            for (int i = 0; i < perThread; i++) {
                                cache.compute(key, new LongAdderFunction(1));
                            }
                        });
                        long result = ByteBuffer.wrap(cache.get(key)).getLong();
                        long expected = (long) threads * perThread;
                        if (result != expected) {
                            throw new IllegalStateException("lost updates: " + result + " of " + expected);
                        }
                        return result + "/" + expected + " increments";
                    } finally {
                        cache.remove(key);
                    }
                });
    }

    private static FeatureProbe persistence() {
        return FeatureProbe.of("persistence",
                "Single member with a file store keeps its entries across a full restart",
                ctx -> {
                    Path directory = Files.createTempDirectory("poc-infinispan-persist");
                    try {
                        String key = "persist-1";
                        byte[] value = {7};

                        EmbeddedCacheManager first = startPersistentManager(directory);
                        first.getCache("poc-persist").put(key, value);
                        first.stop();

                        EmbeddedCacheManager second = startPersistentManager(directory);
                        byte[] reloaded = second.<String, byte[]>getCache("poc-persist").get(key);
                        second.stop();

                        if (!Arrays.equals(reloaded, value)) {
                            throw new IllegalStateException("the entry was not found after the restart");
                        }
                        return "entry survived the restart";
                    } finally {
                        deleteRecursively(directory);
                    }
                });
    }

    private static EmbeddedCacheManager startPersistentManager(Path directory) {
        GlobalConfigurationBuilder global = new GlobalConfigurationBuilder().nonClusteredDefault();
        global.jmx().disable();
        ConfigurationBuilder cache = new ConfigurationBuilder();
        cache.persistence().addSoftIndexFileStore()
                .dataLocation(directory.resolve("data").toString())
                .indexLocation(directory.resolve("index").toString());
        EmbeddedCacheManager manager = new DefaultCacheManager(global.build());
        manager.defineConfiguration("poc-persist", cache.build());
        manager.getCache("poc-persist");
        return manager;
    }

    private static void runConcurrently(int threads, Runnable body) throws Exception {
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
