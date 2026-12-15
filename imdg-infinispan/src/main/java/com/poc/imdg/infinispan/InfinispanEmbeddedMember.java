package com.poc.imdg.infinispan;

import com.poc.imdg.api.CacheEvent;
import com.poc.imdg.api.CacheEventListener;
import com.poc.imdg.api.DistributedLock;
import com.poc.imdg.api.ImdgMember;
import com.poc.imdg.api.ImdgOptions;
import com.poc.imdg.api.Mode;
import com.poc.imdg.api.Person;
import org.infinispan.AdvancedCache;
import org.infinispan.Cache;
import org.infinispan.counter.EmbeddedCounterManagerFactory;
import org.infinispan.counter.api.CounterConfiguration;
import org.infinispan.counter.api.CounterManager;
import org.infinispan.counter.api.CounterType;
import org.infinispan.distribution.DistributionManager;
import org.infinispan.factories.GlobalComponentRegistry;
import org.infinispan.lifecycle.ComponentStatus;
import org.infinispan.lock.EmbeddedClusteredLockManagerFactory;
import org.infinispan.lock.api.ClusteredLock;
import org.infinispan.lock.api.ClusteredLockManager;
import org.infinispan.manager.DefaultCacheManager;
import org.infinispan.manager.EmbeddedCacheManager;
import org.infinispan.notifications.Listener;
import org.infinispan.notifications.cachelistener.annotation.CacheEntryCreated;
import org.infinispan.notifications.cachelistener.annotation.CacheEntryExpired;
import org.infinispan.notifications.cachelistener.annotation.CacheEntryModified;
import org.infinispan.notifications.cachelistener.annotation.CacheEntryRemoved;
import org.infinispan.notifications.cachelistener.event.CacheEntryCreatedEvent;
import org.infinispan.notifications.cachelistener.event.CacheEntryEvent;
import org.infinispan.notifications.cachelistener.event.CacheEntryExpiredEvent;
import org.infinispan.notifications.cachelistener.event.CacheEntryModifiedEvent;
import org.infinispan.notifications.cachelistener.event.CacheEntryRemovedEvent;
import org.infinispan.commons.api.query.Query;
import org.infinispan.remoting.transport.Transport;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One Infinispan member running inside this JVM. */
final class InfinispanEmbeddedMember implements ImdgMember {

    private final EmbeddedCacheManager manager;
    private final ImdgOptions options;
    private volatile boolean terminated;

    InfinispanEmbeddedMember(EmbeddedCacheManager manager, ImdgOptions options) {
        this.manager = manager;
        this.options = options;
    }

    @Override
    public String vendor() {
        return "infinispan";
    }

    @Override
    public Mode mode() {
        return Mode.EMBEDDED;
    }

    @Override
    public String cacheName() {
        return options.cacheName();
    }

    /** The node UUID, not the JGroups address: that one is the host name plus the pid. */
    @Override
    public String memberId() {
        return manager.getAddress().getNodeUUID().toString();
    }

    @Override
    public boolean isRunning() {
        return !terminated && manager.getStatus() == ComponentStatus.RUNNING;
    }

    /**
     * Cuts the member off the cluster by stopping its JGroups channel, without the state
     * hand-over of a normal {@link #close()}. The remaining members rebuild its entries
     * from backups, exactly as they would after a crash.
     */
    @Override
    public void terminate() {
        terminated = true;
        try {
            // DefaultCacheManager keeps its component registry private and there is no
            // public accessor for the transport, so reach it through the field.
            Field field = DefaultCacheManager.class.getDeclaredField("globalComponentRegistry");
            field.setAccessible(true);
            GlobalComponentRegistry registry = (GlobalComponentRegistry) field.get(manager);
            Transport transport = registry.getComponent(Transport.class);
            if (transport != null) {
                transport.stop();
                return;
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            // Fall through to a normal stop.
        }
        manager.stop();
    }

    @Override
    public void close() {
        if (manager.getStatus() != ComponentStatus.TERMINATED) {
            try {
                manager.stop();
            } catch (RuntimeException e) {
                // A member whose transport was already cut off by terminate() can fail to
                // shut down cleanly; it is disconnected from the cluster either way.
            }
        }
    }

    // ------------------------------------------------------------------ map

    private AdvancedCache<String, byte[]> cache() {
        return manager.<String, byte[]>getCache(options.cacheName()).getAdvancedCache();
    }

    private AdvancedCache<String, Object> objects() {
        return manager.<String, Object>getCache(options.objectCacheName()).getAdvancedCache();
    }

    @Override
    public void put(String key, byte[] value) {
        cache().put(key, value);
    }

    @Override
    public byte[] get(String key) {
        return cache().get(key);
    }

    @Override
    public void putAll(Map<String, byte[]> entries) {
        cache().putAll(entries);
    }

    @Override
    public Map<String, byte[]> getAll(Collection<String> keys) {
        return cache().getAll(new HashSet<>(keys));
    }

    @Override
    public boolean putIfAbsent(String key, byte[] value) {
        return cache().putIfAbsent(key, value) == null;
    }

    @Override
    public boolean replace(String key, byte[] value) {
        return cache().replace(key, value) != null;
    }

    @Override
    public boolean remove(String key, byte[] value) {
        return cache().remove(key, value);
    }

    @Override
    public void remove(String key) {
        cache().remove(key);
    }

    @Override
    public boolean containsKey(String key) {
        return cache().containsKey(key);
    }

    @Override
    public long size() {
        return cache().size();
    }

    @Override
    public void clear() {
        cache().clear();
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
     * The members, labelled with their node UUID.
     *
     * <p>The JGroups address of a node is its host name plus the process id, which would
     * put the name of the machine into every result file. The UUID identifies the node
     * just as well and reveals nothing about the host.
     */
    @Override
    public List<String> members() {
        List<String> ids = new ArrayList<>();
        manager.getMembers().forEach(address -> ids.add(address.getNodeUUID().toString()));
        ids.sort(String::compareTo);
        return ids;
    }

    @Override
    public boolean isClusterSafe() {
        if (manager.getStatus() != ComponentStatus.RUNNING) {
            return false;
        }
        DistributionManager distribution = cache().getDistributionManager();
        return distribution != null && !distribution.isRehashInProgress() && distribution.isJoinComplete();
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
                // The member may be mid-shutdown; keep polling until the deadline.
            }
            sleep(50);
        }
        return false;
    }

    void awaitClusterSize(int expected, long timeoutMillis) {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (manager.getMembers().size() == expected) {
                return;
            }
            sleep(50);
        }
        throw new IllegalStateException("Cluster did not reach " + expected + " members within "
                + timeoutMillis + " ms; saw " + manager.getMembers().size());
    }

    @Override
    public String describe() {
        return "infinispan " + manager.getCacheManagerInfo().getVersion() + " (EMBEDDED), cluster="
                + options.clusterName() + ", members=" + manager.getMembers().size()
                + ", owners=" + (options.backupCount() + 1);
    }

    // -------------------------------------------------------------- features

    /** {@code ClusteredLock} from the clustered-lock module. */
    @Override
    public DistributedLock lock(String name) {
        ClusteredLockManager locks = EmbeddedClusteredLockManagerFactory.from(manager);
        if (!locks.isDefined(name)) {
            locks.defineLock(name);
        }
        ClusteredLock lock = locks.get(name);
        return new DistributedLock() {
            @Override
            public boolean tryLock(long timeoutMillis) throws InterruptedException {
                try {
                    return lock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS)
                            .get(timeoutMillis + 5_000, TimeUnit.MILLISECONDS);
                } catch (ExecutionException | TimeoutException e) {
                    throw new IllegalStateException("Could not acquire lock '" + name + "'", e);
                }
            }

            @Override
            public void lock() throws InterruptedException {
                try {
                    lock.lock().get();
                } catch (ExecutionException e) {
                    throw new IllegalStateException("Could not acquire lock '" + name + "'", e);
                }
            }

            @Override
            public void unlock() {
                try {
                    if (lock.isLockedByMe().get()) {
                        lock.unlock().get();
                    }
                } catch (ExecutionException e) {
                    throw new IllegalStateException("Could not release lock '" + name + "'", e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while releasing lock '" + name + "'", e);
                }
            }

            @Override
            public void close() {
                unlock();
            }
        };
    }

    /** Strong counter from the clustered-counter module. */
    @Override
    public long incrementAndGet(String name) {
        CounterManager counters = EmbeddedCounterManagerFactory.asCounterManager(manager);
        if (!counters.isDefined(name)) {
            counters.defineCounter(name, CounterConfiguration.builder(CounterType.UNBOUNDED_STRONG)
                    .initialValue(0).build());
        }
        return counters.getStrongCounter(name).sync().incrementAndGet();
    }

    @Override
    public AutoCloseable addListener(CacheEventListener listener) {
        Cache<String, byte[]> cache = manager.getCache(options.cacheName());
        EntryListener delegate = new EntryListener(listener);
        cache.addListener(delegate);
        return () -> cache.removeListener(delegate);
    }

    @Override
    public List<String> queryEqual(String field, String value) {
        List<Object> rows = objects()
                .query("SELECT p.id FROM " + Person.class.getName() + " p WHERE p." + field + " = :value")
                .setParameter("value", value)
                .list();
        List<String> keys = new ArrayList<>();
        for (Object row : rows) {
            keys.add(String.valueOf(row));
        }
        return keys;
    }

    @Override
    public <T> T unwrap(Class<T> type) {
        if (!type.isInstance(manager)) {
            throw new UnsupportedOperationException(
                    "Infinispan handle is " + manager.getClass().getName() + ", not " + type.getName());
        }
        return type.cast(manager);
    }

    @Listener
    static final class EntryListener {

        private final CacheEventListener target;

        EntryListener(CacheEventListener target) {
            this.target = target;
        }

        @CacheEntryCreated
        public void created(CacheEntryCreatedEvent<String, byte[]> event) {
            publish(event, CacheEvent.Type.CREATED);
        }

        @CacheEntryModified
        public void modified(CacheEntryModifiedEvent<String, byte[]> event) {
            publish(event, CacheEvent.Type.UPDATED);
        }

        @CacheEntryRemoved
        public void removed(CacheEntryRemovedEvent<String, byte[]> event) {
            publish(event, CacheEvent.Type.REMOVED);
        }

        @CacheEntryExpired
        public void expired(CacheEntryExpiredEvent<String, byte[]> event) {
            publish(event, CacheEvent.Type.EXPIRED);
        }

        private void publish(CacheEntryEvent<String, byte[]> event, CacheEvent.Type type) {
            target.onEvent(new CacheEvent(type, event.getKey(), String.valueOf(event.getSource())));
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the cluster", e);
        }
    }
}
