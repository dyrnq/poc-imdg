package com.poc.imdg.it;

import com.poc.imdg.api.CacheEvent;
import com.poc.imdg.api.DistributedLock;
import com.poc.imdg.api.ImdgClient;
import com.poc.imdg.api.ImdgCluster;
import com.poc.imdg.api.ImdgMember;
import com.poc.imdg.api.ImdgOptions;
import com.poc.imdg.api.ImdgProvider;
import com.poc.imdg.api.People;
import com.poc.imdg.api.Person;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The same checks against a three-member embedded cluster of either product. */
abstract class AbstractEmbeddedClusterTest {

    private static final int MEMBERS = 3;
    private static final long CLUSTER_TIMEOUT_MILLIS = 60_000;

    private ImdgCluster cluster;
    private ImdgClient client;

    protected abstract ImdgProvider provider();

    /** Each product gets its own cluster name so that a leftover member cannot join by accident. */
    protected abstract String clusterName();

    @BeforeEach
    void startCluster() {
        cluster = provider().startEmbedded(ImdgOptions.embedded(clusterName(), MEMBERS));
        client = cluster.first();
    }

    @AfterEach
    void stopCluster() {
        if (cluster != null) {
            cluster.close();
        }
    }

    @Test
    void singleEntriesRoundTrip() {
        String key = "crud-" + UUID.randomUUID();
        byte[] value = {1, 2, 3};
        client.put(key, value);
        assertArrayEquals(value, client.get(key));
        assertTrue(client.containsKey(key));
        client.remove(key);
        assertNull(client.get(key));
        assertFalse(client.containsKey(key));
    }

    @Test
    void batchedEntriesRoundTrip() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        for (int i = 0; i < 500; i++) {
            entries.put("batch-" + UUID.randomUUID(), new byte[]{(byte) i});
        }
        client.putAll(entries);
        Map<String, byte[]> loaded = client.getAll(entries.keySet());
        assertEquals(entries.size(), loaded.size());
        entries.forEach((key, value) -> assertArrayEquals(value, loaded.get(key)));
    }

    @Test
    void conditionalOperationsCompareAndSet() {
        String key = "cond-" + UUID.randomUUID();
        byte[] first = {1};
        byte[] second = {2};
        assertTrue(client.putIfAbsent(key, first));
        assertFalse(client.putIfAbsent(key, second));
        assertFalse(client.replace("cond-missing-" + UUID.randomUUID(), first));
        assertTrue(client.replace(key, second));
        assertFalse(client.remove(key, first));
        assertTrue(client.remove(key, second));
        assertFalse(client.containsKey(key));
    }

    @Test
    void plainObjectsRoundTrip() {
        String key = "pojo-" + UUID.randomUUID();
        client.putObject(key, new Person("id-1", "Alice", People.BEIJING, 30));
        Person loaded = assertInstanceOf(Person.class, client.getObject(key));
        assertEquals("id-1", loaded.getId());
        assertEquals("Alice", loaded.getName());
        assertEquals(People.BEIJING, loaded.getCity());
        assertEquals(30, loaded.getAge());
    }

    @Test
    void equalityQueryFindsTheRightPeople() {
        int expected = People.seed(client, 100);
        assertEquals(expected, client.queryEqual("city", People.BEIJING).size());
    }

    @Test
    void lockSerialisesConcurrentWriters() throws Exception {
        String key = "locked-" + UUID.randomUUID();
        int threads = 4;
        int perThread = 250;
        client.put(key, new byte[Long.BYTES]);
        DistributedLock lock = client.lock("test-lock-" + UUID.randomUUID());
        runConcurrently(threads, () -> {
            for (int i = 0; i < perThread; i++) {
                try {
                    lock.lock();
                    try {
                        long current = ByteBuffer.wrap(client.get(key)).getLong();
                        client.put(key, ByteBuffer.allocate(Long.BYTES).putLong(current + 1).array());
                    } finally {
                        lock.unlock();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }
        });
        assertEquals((long) threads * perThread, ByteBuffer.wrap(client.get(key)).getLong());
    }

    @Test
    void counterIsExactUnderConcurrency() throws Exception {
        String name = "test-counter-" + UUID.randomUUID();
        int threads = 8;
        int perThread = 1_000;
        runConcurrently(threads, () -> {
            for (int i = 0; i < perThread; i++) {
                client.incrementAndGet(name);
            }
        });
        assertEquals((long) threads * perThread + 1, client.incrementAndGet(name));
    }

    /**
     * Tries several keys: an embedded Infinispan member only hears events for the entries it
     * owns, while Hazelcast delivers every event to every registered member.
     */
    @Test
    void listenerSeesEntryEvents() throws Exception {
        List<CacheEvent> events = Collections.synchronizedList(new ArrayList<>());
        AutoCloseable handle = client.addListener(events::add);
        try {
            for (int attempt = 1; attempt <= 30; attempt++) {
                String key = "listen-" + UUID.randomUUID();
                events.clear();
                client.put(key, new byte[]{1});
                client.put(key, new byte[]{2});
                client.remove(key);
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(700);
                while (System.nanoTime() < deadline && !hasAllThree(events)) {
                    Thread.sleep(20);
                }
                if (hasAllThree(events)) {
                    return;
                }
            }
            throw new AssertionError("no key produced all three events; last seen: " + events);
        } finally {
            handle.close();
        }
    }

    @Test
    void everyEntrySurvivesAMemberCrash() throws InterruptedException {
        int keys = 5_000;
        byte[] payload = new byte[128];
        for (int start = 0; start < keys; start += 500) {
            Map<String, byte[]> entries = new LinkedHashMap<>();
            for (int i = start; i < start + 500; i++) {
                entries.put("key-" + i, payload);
            }
            client.putAll(entries);
        }

        cluster.members().get(MEMBERS - 1).terminate();

        // The survivors notice the failure on their own; that is the availability property.
        awaitMemberCount(MEMBERS - 1, CLUSTER_TIMEOUT_MILLIS);
        for (int i = 0; i < keys; i++) {
            assertNotNull(client.get("key-" + i), "key-" + i + " was lost");
        }

        // Hazelcast's own cluster-safety check asks every member, including the one that
        // just died, so the first call after the crash waits for the invocation timeout
        // (120 s by default). The budget has to cover that.
        assertTrue(client.awaitClusterSafe(3 * CLUSTER_TIMEOUT_MILLIS),
                "the cluster did not become safe again");
        assertEquals(MEMBERS - 1, client.members().size());
    }

    private void awaitMemberCount(int expected, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (client.members().size() == expected) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("the cluster still has " + client.members().size()
                + " members, expected " + expected);
    }

    @Test
    void aMemberCanJoinAndLeave() {
        ImdgMember extra = cluster.addMember();
        assertEquals(MEMBERS + 1, client.members().size());

        extra.terminate();
        assertTrue(client.awaitClusterSafe(CLUSTER_TIMEOUT_MILLIS), "the cluster did not become safe again");
        assertEquals(MEMBERS, client.members().size());

        cluster.addMember();
        assertTrue(client.awaitClusterSafe(CLUSTER_TIMEOUT_MILLIS), "the cluster did not become safe again");
        assertEquals(MEMBERS + 1, client.members().size());
    }

    private static boolean hasAllThree(List<CacheEvent> events) {
        Set<CacheEvent.Type> types = new HashSet<>();
        synchronized (events) {
            for (CacheEvent event : events) {
                types.add(event.type());
            }
        }
        return types.containsAll(Arrays.asList(
                CacheEvent.Type.CREATED, CacheEvent.Type.UPDATED, CacheEvent.Type.REMOVED));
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
}
