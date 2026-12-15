package com.poc.imdg.hazelcast;

import com.hazelcast.core.EntryEvent;
import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.map.IMap;
import com.hazelcast.map.listener.EntryAddedListener;
import com.hazelcast.map.listener.EntryEvictedListener;
import com.hazelcast.map.listener.EntryExpiredListener;
import com.hazelcast.map.listener.EntryRemovedListener;
import com.hazelcast.map.listener.EntryUpdatedListener;
import com.hazelcast.map.listener.MapListener;
import com.hazelcast.query.Predicates;
import com.poc.imdg.api.CacheEvent;
import com.poc.imdg.api.CacheEventListener;
import com.poc.imdg.api.DistributedLock;
import com.poc.imdg.api.ImdgClient;
import com.poc.imdg.api.ImdgOptions;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Shared implementation of {@link ImdgClient} on top of {@link IMap}. */
abstract class HazelcastAdapter implements ImdgClient {

    protected final HazelcastInstance hz;
    protected final ImdgOptions options;

    HazelcastAdapter(HazelcastInstance hz, ImdgOptions options) {
        this.hz = hz;
        this.options = options;
    }

    private IMap<String, byte[]> map() {
        return hz.getMap(options.cacheName());
    }

    private IMap<String, Object> objects() {
        return hz.getMap(options.objectCacheName());
    }

    @Override
    public String vendor() {
        return "hazelcast";
    }

    @Override
    public String cacheName() {
        return options.cacheName();
    }

    // ------------------------------------------------------------------ map

    @Override
    public void put(String key, byte[] value) {
        map().put(key, value);
    }

    @Override
    public byte[] get(String key) {
        return map().get(key);
    }

    @Override
    public void putAll(Map<String, byte[]> entries) {
        map().putAll(entries);
    }

    @Override
    public Map<String, byte[]> getAll(Collection<String> keys) {
        return map().getAll(new java.util.HashSet<>(keys));
    }

    @Override
    public boolean putIfAbsent(String key, byte[] value) {
        return map().putIfAbsent(key, value) == null;
    }

    @Override
    public boolean replace(String key, byte[] value) {
        return map().replace(key, value) != null;
    }

    @Override
    public boolean remove(String key, byte[] value) {
        return map().remove(key, value);
    }

    @Override
    public void remove(String key) {
        map().remove(key);
    }

    @Override
    public boolean containsKey(String key) {
        return map().containsKey(key);
    }

    @Override
    public long size() {
        return map().size();
    }

    @Override
    public void clear() {
        map().clear();
    }

    // --------------------------------------------------------------- objects

    @Override
    public void putObject(String key, Object value) {
        objects().put(key, value);
    }

    @Override
    public Object getObject(String key) {
        return objects().get(key);
    }

    @Override
    public void clearObjects() {
        objects().clear();
    }

    // --------------------------------------------------------------- cluster

    /**
     * The members, labelled with their UUID.
     *
     * <p>The address of a member is its host name or IP and the port it listens on, which
     * would put the name of the machine or the address of the container into every result
     * file. The UUID identifies the node just as well.
     */
    @Override
    public List<String> members() {
        List<String> ids = new ArrayList<>();
        hz.getCluster().getMembers().forEach(member -> ids.add(member.getUuid().toString()));
        ids.sort(String::compareTo);
        return ids;
    }

    @Override
    public boolean isClusterSafe() {
        return hz.getPartitionService().isClusterSafe();
    }

    @Override
    public boolean awaitClusterSafe(long timeoutMillis) {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            try {
                if (isClusterSafe()) {
                    return true;
                }
            } catch (RuntimeException e) {
                // The member may be leaving the cluster; keep polling until the deadline.
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    @Override
    public String describe() {
        return "hazelcast " + version() + " (" + mode() + "), cluster=" + options.clusterName()
                + ", members=" + members().size()
                + ", partitions=" + hz.getPartitionService().getPartitions().size();
    }

    static String version() {
        return com.hazelcast.instance.BuildInfoProvider.getBuildInfo().getVersion();
    }

    // -------------------------------------------------------------- features

    /**
     * IMap lock: reentrant and cluster-wide, but AP. The lock is held by the key's partition
     * owner and is not replicated to backups, so a member failure can lose it.
     */
    @Override
    public DistributedLock lock(String name) {
        IMap<String, byte[]> locks = hz.getMap(options.cacheName() + "-locks");
        return new DistributedLock() {
            // IMap cannot tell whether the calling thread holds a lock, so the handle remembers.
            private volatile Thread owner;

            @Override
            public boolean tryLock(long timeoutMillis) throws InterruptedException {
                if (locks.tryLock(name, timeoutMillis, TimeUnit.MILLISECONDS)) {
                    owner = Thread.currentThread();
                    return true;
                }
                return false;
            }

            @Override
            public void lock() throws InterruptedException {
                locks.lock(name);
                owner = Thread.currentThread();
            }

            @Override
            public void unlock() {
                if (owner == Thread.currentThread()) {
                    owner = null;
                    locks.unlock(name);
                }
            }

            @Override
            public void close() {
                unlock();
            }
        };
    }

    /**
     * Atomic counter without the CP subsystem, which is an Enterprise feature in 5.7: the
     * increment runs as an entry processor on the key's owner, which serialises it there.
     * The linearizable {@code AtomicLong} of the CP subsystem is checked by its own probe.
     */
    @Override
    public long incrementAndGet(String name) {
        return hz.<String, byte[]>getMap(options.cacheName() + "-counters")
                .executeOnKey(name, new LongAdderEntryProcessor(1));
    }

    @Override
    public AutoCloseable addListener(CacheEventListener listener) {
        IMap<String, byte[]> map = map();
        UUID id = map.addEntryListener(new EventForwarder(listener), false);
        return () -> map.removeEntryListener(id);
    }

    @Override
    public List<String> queryEqual(String field, String value) {
        return new ArrayList<>(objects().keySet(Predicates.equal(field, value)));
    }

    @Override
    public <T> T unwrap(Class<T> type) {
        if (!type.isInstance(hz)) {
            throw new UnsupportedOperationException(
                    "Hazelcast handle is " + hz.getClass().getName() + ", not " + type.getName());
        }
        return type.cast(hz);
    }

    /** Turns the five entry events of an {@link IMap} into vendor-neutral events. */
    private static final class EventForwarder implements
            EntryAddedListener<String, byte[]>, EntryUpdatedListener<String, byte[]>,
            EntryRemovedListener<String, byte[]>, EntryEvictedListener<String, byte[]>,
            EntryExpiredListener<String, byte[]> {

        private final CacheEventListener target;

        EventForwarder(CacheEventListener target) {
            this.target = target;
        }

        @Override
        public void entryAdded(EntryEvent<String, byte[]> event) {
            publish(event, CacheEvent.Type.CREATED);
        }

        @Override
        public void entryUpdated(EntryEvent<String, byte[]> event) {
            publish(event, CacheEvent.Type.UPDATED);
        }

        @Override
        public void entryRemoved(EntryEvent<String, byte[]> event) {
            publish(event, CacheEvent.Type.REMOVED);
        }

        @Override
        public void entryEvicted(EntryEvent<String, byte[]> event) {
            publish(event, CacheEvent.Type.REMOVED);
        }

        @Override
        public void entryExpired(EntryEvent<String, byte[]> event) {
            publish(event, CacheEvent.Type.EXPIRED);
        }

        private void publish(EntryEvent<String, byte[]> event, CacheEvent.Type type) {
            String source = event.getMember() == null ? "unknown" : event.getMember().getAddress().toString();
            target.onEvent(new CacheEvent(type, event.getKey(), source));
        }
    }
}
