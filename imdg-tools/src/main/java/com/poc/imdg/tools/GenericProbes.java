package com.poc.imdg.tools;

import com.poc.imdg.api.CacheEvent;
import com.poc.imdg.api.DistributedLock;
import com.poc.imdg.api.FeatureProbe;
import com.poc.imdg.api.ImdgClient;
import com.poc.imdg.api.People;
import com.poc.imdg.api.Person;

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
import java.util.concurrent.TimeUnit;

/** Capability checks written against the vendor-neutral API only. */
public final class GenericProbes {

    private GenericProbes() {
    }

    public static List<FeatureProbe> all() {
        return List.of(mapCrud(), mapBatch(), mapConditional(), objectPojo(), queryEqual(),
                lockMutex(), counterAtomic(), listener());
    }

    private static FeatureProbe mapCrud() {
        return FeatureProbe.of("map-crud", "put, get, containsKey and remove on single entries",
                ctx -> {
                    ImdgClient client = ctx.client();
                    String key = "crud-" + UUID.randomUUID();
                    byte[] value = {1, 2, 3};
                    client.put(key, value);
                    if (!Arrays.equals(client.get(key), value)) {
                        throw new IllegalStateException("get returned a different value");
                    }
                    if (!client.containsKey(key)) {
                        throw new IllegalStateException("containsKey did not see the entry");
                    }
                    client.remove(key);
                    if (client.get(key) != null || client.containsKey(key)) {
                        throw new IllegalStateException("the entry survived remove");
                    }
                    return "put/get/containsKey/remove";
                });
    }

    private static FeatureProbe mapBatch() {
        return FeatureProbe.of("map-batch", "putAll and getAll of 500 entries in one call",
                ctx -> {
                    ImdgClient client = ctx.client();
                    int count = 500;
                    Map<String, byte[]> entries = new LinkedHashMap<>();
                    for (int i = 0; i < count; i++) {
                        entries.put("batch-" + UUID.randomUUID(), new byte[]{(byte) i});
                    }
                    client.putAll(entries);
                    Map<String, byte[]> loaded = client.getAll(entries.keySet());
                    try {
                        if (loaded.size() != count) {
                            throw new IllegalStateException("getAll returned " + loaded.size() + " of " + count);
                        }
                        for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                            if (!Arrays.equals(loaded.get(entry.getKey()), entry.getValue())) {
                                throw new IllegalStateException("getAll returned a different value for " + entry.getKey());
                            }
                        }
                        return count + "/" + count + " entries";
                    } finally {
                        entries.keySet().forEach(client::remove);
                    }
                });
    }

    private static FeatureProbe mapConditional() {
        return FeatureProbe.of("map-conditional", "putIfAbsent, replace and remove(key, value) compare-and-set semantics",
                ctx -> {
                    ImdgClient client = ctx.client();
                    String key = "cond-" + UUID.randomUUID();
                    byte[] first = {1};
                    byte[] second = {2};
                    if (!client.putIfAbsent(key, first)) {
                        throw new IllegalStateException("the first putIfAbsent did not insert");
                    }
                    if (client.putIfAbsent(key, second)) {
                        throw new IllegalStateException("the second putIfAbsent reported an insert");
                    }
                    if (client.replace("cond-missing-" + UUID.randomUUID(), first)) {
                        throw new IllegalStateException("replace on an absent key reported success");
                    }
                    if (!client.replace(key, second)) {
                        throw new IllegalStateException("replace on an existing key failed");
                    }
                    if (client.remove(key, first)) {
                        throw new IllegalStateException("remove with a stale value removed the entry");
                    }
                    if (!client.remove(key, second)) {
                        throw new IllegalStateException(
                                "remove(key, value) reported false although the entry holds exactly that value");
                    }
                    if (client.containsKey(key)) {
                        throw new IllegalStateException("the entry survived remove(key, value)");
                    }
                    return "putIfAbsent/replace/remove(key, value)";
                });
    }

    private static FeatureProbe objectPojo() {
        return FeatureProbe.of("object-pojo", "A plain Java object survives a put/get round trip",
                ctx -> {
                    ImdgClient client = ctx.client();
                    String key = "pojo-" + UUID.randomUUID();
                    client.putObject(key, new Person("id-1", "Alice", People.BEIJING, 30));
                    Object loaded = client.getObject(key);
                    client.remove(key);
                    if (!(loaded instanceof Person person)
                            || !"id-1".equals(person.getId())
                            || !"Alice".equals(person.getName())
                            || !People.BEIJING.equals(person.getCity())
                            || person.getAge() != 30) {
                        throw new IllegalStateException("got back " + loaded);
                    }
                    return "Person round trip";
                });
    }

    private static FeatureProbe queryEqual() {
        return FeatureProbe.of("query-equal", "Equality query on a POJO attribute returns the matching keys",
                ctx -> {
                    int expected = People.seed(ctx.client(), 100);
                    List<String> keys = ctx.client().queryEqual("city", People.BEIJING);
                    if (keys.size() != expected) {
                        throw new IllegalStateException("expected " + expected + " keys, got " + keys.size());
                    }
                    return keys.size() + "/" + expected + " keys";
                });
    }

    private static FeatureProbe lockMutex() {
        return FeatureProbe.of("lock-mutex", "A cluster-wide lock serialises read-modify-write from 4 threads",
                ctx -> {
                    ImdgClient client = ctx.client();
                    String key = "locked-" + UUID.randomUUID();
                    int threads = 4;
                    int perThread = 500;
                    client.put(key, new byte[Long.BYTES]);
                    DistributedLock lock = client.lock("probe-lock-" + UUID.randomUUID());
                    try {
                        Concurrency.run(threads, () -> {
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
                        long result = ByteBuffer.wrap(client.get(key)).getLong();
                        long expected = (long) threads * perThread;
                        if (result != expected) {
                            throw new IllegalStateException("lost updates: " + result + " of " + expected);
                        }
                        return result + "/" + expected + " increments";
                    } finally {
                        client.remove(key);
                    }
                });
    }

    private static FeatureProbe counterAtomic() {
        return FeatureProbe.of("counter-atomic", "A distributed counter is exact under 8 concurrent threads",
                ctx -> {
                    ImdgClient client = ctx.client();
                    String name = "probe-counter-" + UUID.randomUUID();
                    int threads = 8;
                    int perThread = 1_000;
                    Concurrency.run(threads, () -> {
                        for (int i = 0; i < perThread; i++) {
                            client.incrementAndGet(name);
                        }
                    });
                    // One more increment is the read-back: it must be the total plus one.
                    long result = client.incrementAndGet(name) - 1;
                    long expected = (long) threads * perThread;
                    if (result != expected) {
                        throw new IllegalStateException("lost updates: " + result + " of " + expected);
                    }
                    return result + "/" + expected + " increments";
                });
    }

    /**
     * Tries a few keys because an embedded Infinispan member only hears events for the
     * entries it owns, while listeners of the other product are cluster-wide.
     */
    private static FeatureProbe listener() {
        return FeatureProbe.of("listener", "Entry created, updated and removed events reach a listener",
                ctx -> {
                    ImdgClient client = ctx.client();
                    List<CacheEvent> events = Collections.synchronizedList(new ArrayList<>());
                    AutoCloseable handle = client.addListener(events::add);
                    try {
                        // The events come from the member that owns the key, so a busy
                        // machine needs more time than a quiet one.
                        for (int attempt = 1; attempt <= 15; attempt++) {
                            String key = "listen-" + UUID.randomUUID();
                            events.clear();
                            client.put(key, new byte[]{1});
                            client.put(key, new byte[]{2});
                            client.remove(key);
                            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                            while (System.nanoTime() < deadline && !hasAllThree(events)) {
                                Thread.sleep(20);
                            }
                            if (hasAllThree(events)) {
                                return "created/updated/removed (key " + attempt + ")";
                            }
                        }
                        throw new IllegalStateException("no key produced all three events; last seen: " + events);
                    } finally {
                        handle.close();
                    }
                });
    }

    private static boolean hasAllThree(List<CacheEvent> events) {
        Set<CacheEvent.Type> types = new HashSet<>();
        synchronized (events) {
            for (CacheEvent event : events) {
                types.add(event.type());
            }
        }
        return types.contains(CacheEvent.Type.CREATED)
                && types.contains(CacheEvent.Type.UPDATED)
                && types.contains(CacheEvent.Type.REMOVED);
    }
}
