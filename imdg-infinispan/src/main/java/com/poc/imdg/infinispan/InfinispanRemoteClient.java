package com.poc.imdg.infinispan;

import com.poc.imdg.api.CacheEvent;
import com.poc.imdg.api.CacheEventListener;
import com.poc.imdg.api.DistributedLock;
import com.poc.imdg.api.ImdgClient;
import com.poc.imdg.api.ImdgOptions;
import com.poc.imdg.api.Mode;
import com.poc.imdg.api.Person;
import com.poc.imdg.api.PersonInitializer;
import org.infinispan.client.hotrod.MetadataValue;
import org.infinispan.client.hotrod.RemoteCache;
import org.infinispan.client.hotrod.RemoteCacheManager;
import org.infinispan.client.hotrod.RemoteCounterManagerFactory;
import org.infinispan.client.hotrod.annotation.ClientCacheEntryCreated;
import org.infinispan.client.hotrod.annotation.ClientCacheEntryExpired;
import org.infinispan.client.hotrod.annotation.ClientCacheEntryModified;
import org.infinispan.client.hotrod.annotation.ClientCacheEntryRemoved;
import org.infinispan.client.hotrod.annotation.ClientListener;
import org.infinispan.client.hotrod.configuration.Configuration;
import org.infinispan.client.hotrod.configuration.ConfigurationBuilder;
import org.infinispan.client.hotrod.configuration.NearCacheMode;
import org.infinispan.client.hotrod.event.ClientCacheEntryCreatedEvent;
import org.infinispan.client.hotrod.event.ClientCacheEntryExpiredEvent;
import org.infinispan.client.hotrod.event.ClientCacheEntryModifiedEvent;
import org.infinispan.client.hotrod.event.ClientCacheEntryRemovedEvent;
import org.infinispan.commons.util.Version;
import org.infinispan.counter.api.CounterConfiguration;
import org.infinispan.counter.api.CounterManager;
import org.infinispan.counter.api.CounterType;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A Hot Rod client connected to a separately deployed Infinispan cluster. */
final class InfinispanRemoteClient implements ImdgClient {

    private final RemoteCacheManager manager;
    private final RemoteCache<String, byte[]> cache;
    private final RemoteCache<String, Object> objects;
    private final ImdgOptions options;

    InfinispanRemoteClient(ImdgOptions options) {
        this.options = options;
        this.manager = new RemoteCacheManager(clientConfiguration(options));
        this.cache = requireCache(options.cacheName());
        this.objects = requireCache(options.objectCacheName());
    }

    private static Configuration clientConfiguration(ImdgOptions options) {
        ConfigurationBuilder builder = new ConfigurationBuilder();
        for (String address : options.addresses()) {
            int colon = address.lastIndexOf(':');
            builder.addServer().host(address.substring(0, colon)).port(Integer.parseInt(address.substring(colon + 1)));
        }
        if (options.username() != null) {
            builder.security().authentication()
                    .enable()
                    .username(options.username())
                    .password(options.password().toCharArray())
                    .realm("default")
                    .saslMechanism("SCRAM-SHA-512");
        }
        // The default marshaller is Protostream; it needs to know how to handle Person.
        builder.addContextInitializer(new PersonInitializer());
        // Without the previous value, Hot Rod reports every putIfAbsent / replace as "nothing there".
        builder.forceReturnValues(true);
        builder.socketTimeout(10_000);
        if (options.nearCache()) {
            builder.remoteCache(options.cacheName())
                    .nearCacheMode(NearCacheMode.INVALIDATED).nearCacheMaxEntries(10_000);
            builder.remoteCache(options.objectCacheName())
                    .nearCacheMode(NearCacheMode.INVALIDATED).nearCacheMaxEntries(10_000);
        }
        return builder.build();
    }

    private <K, V> RemoteCache<K, V> requireCache(String name) {
        RemoteCache<K, V> remoteCache = manager.getCache(name);
        if (remoteCache == null) {
            throw new IllegalStateException("Cache '" + name + "' is not defined on the server");
        }
        return remoteCache;
    }

    @Override
    public String vendor() {
        return "infinispan";
    }

    @Override
    public Mode mode() {
        return Mode.CLIENT;
    }

    @Override
    public String cacheName() {
        return options.cacheName();
    }

    // ------------------------------------------------------------------ map

    @Override
    public void put(String key, byte[] value) {
        cache.put(key, value);
    }

    @Override
    public byte[] get(String key) {
        return cache.get(key);
    }

    @Override
    public void putAll(Map<String, byte[]> entries) {
        cache.putAll(entries);
    }

    @Override
    public Map<String, byte[]> getAll(Collection<String> keys) {
        return cache.getAll(new HashSet<>(keys));
    }

    @Override
    public boolean putIfAbsent(String key, byte[] value) {
        return cache.putIfAbsent(key, value) == null;
    }

    @Override
    public boolean replace(String key, byte[] value) {
        return cache.replace(key, value) != null;
    }

    /**
     * Conditional remove.
     *
     * <p>The stock {@code RemoteCache.remove(key, value)} of 16.3.3 compares the values with
     * {@code equals()}, which for a {@code byte[]} compares references, so it never matches
     * and always reports false. This implementation compares the bytes and removes the entry
     * by its version, which is what the caller means.
     */
    @Override
    public boolean remove(String key, byte[] value) {
        MetadataValue<byte[]> current = cache.getWithMetadata(key);
        if (current == null || current.getValue() == null
                || !Arrays.equals(current.getValue(), value)) {
            return false;
        }
        return cache.removeWithVersion(key, current.getVersion());
    }

    @Override
    public void remove(String key) {
        cache.remove(key);
    }

    @Override
    public boolean containsKey(String key) {
        return cache.containsKey(key);
    }

    @Override
    public long size() {
        return cache.size();
    }

    @Override
    public void clear() {
        cache.clear();
    }

    // --------------------------------------------------------------- objects

    @Override
    public void putObject(String key, Object value) {
        objects.put(key, value);
    }

    @Override
    public Object getObject(String key) {
        return objects.get(key);
    }

    @Override
    public void clearObjects() {
        objects.clear();
    }

    // --------------------------------------------------------------- cluster

    @Override
    public List<String> members() {
        // The client knows every server under both the name it dialled and the address the
        // cluster reported; count each member once, by its IP address.
        Set<String> unique = new LinkedHashSet<>();
        for (String server : manager.getServers()) {
            int colon = server.lastIndexOf(':');
            try {
                unique.add(InetAddress.getByName(server.substring(0, colon)).getHostAddress()
                        + server.substring(colon));
            } catch (UnknownHostException e) {
                unique.add(server);
            }
        }
        List<String> servers = new ArrayList<>(unique);
        servers.sort(String::compareTo);
        return servers;
    }

    /**
     * A Hot Rod client cannot see rebalance state, so this only reports whether the client
     * still sees at least {@link ImdgOptions#minMembers()} servers. The HA tool measures the
     * real recovery time from the outside, by probing keys.
     */
    @Override
    public boolean isClusterSafe() {
        return manager.getServers().length >= Math.max(1, options.minMembers());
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
                // The client may be reconnecting; keep polling until the deadline.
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
        return "infinispan " + Version.getVersion() + " (CLIENT, Hot Rod), cluster=" + options.clusterName()
                + ", servers=" + members().size();
    }

    // -------------------------------------------------------------- features

    @Override
    public DistributedLock lock(String name) {
        throw new UnsupportedOperationException(
                "Hot Rod exposes no lock API; a remote lock needs a server-side task or the Clustered Lock REST endpoint");
    }

    /** Strong counter from the clustered-counter module on the server. */
    @Override
    public long incrementAndGet(String name) {
        CounterManager counters = RemoteCounterManagerFactory.asCounterManager(manager);
        if (!counters.isDefined(name)) {
            counters.defineCounter(name, CounterConfiguration.builder(CounterType.UNBOUNDED_STRONG)
                    .initialValue(0).build());
        }
        return counters.getStrongCounter(name).sync().incrementAndGet();
    }

    @Override
    public AutoCloseable addListener(CacheEventListener listener) {
        ClientEntryListener delegate = new ClientEntryListener(listener);
        cache.addClientListener(delegate);
        return () -> cache.removeClientListener(delegate);
    }

    /**
     * Ickle over Hot Rod. The server needs the Person schema for this, which it gets from
     * the initializer registered in the imdg-api jar on its classpath. A projection comes
     * back as an Object[] with one element per selected field.
     */
    @Override
    public List<String> queryEqual(String field, String value) {
        List<Object> rows = objects
                .query("SELECT p.id FROM " + Person.class.getName() + " p WHERE p." + field + " = :value")
                .setParameter("value", value)
                .list();
        List<String> keys = new ArrayList<>();
        for (Object row : rows) {
            keys.add(String.valueOf(row instanceof Object[] projection ? projection[0] : row));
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

    @Override
    public void close() {
        manager.stop();
    }

    @ClientListener
    static final class ClientEntryListener {

        private final CacheEventListener target;

        ClientEntryListener(CacheEventListener target) {
            this.target = target;
        }

        @ClientCacheEntryCreated
        public void created(ClientCacheEntryCreatedEvent<String> event) {
            target.onEvent(new CacheEvent(CacheEvent.Type.CREATED, event.getKey(), "server"));
        }

        @ClientCacheEntryModified
        public void modified(ClientCacheEntryModifiedEvent<String> event) {
            target.onEvent(new CacheEvent(CacheEvent.Type.UPDATED, event.getKey(), "server"));
        }

        @ClientCacheEntryRemoved
        public void removed(ClientCacheEntryRemovedEvent<String> event) {
            target.onEvent(new CacheEvent(CacheEvent.Type.REMOVED, event.getKey(), "server"));
        }

        @ClientCacheEntryExpired
        public void expired(ClientCacheEntryExpiredEvent<String> event) {
            target.onEvent(new CacheEvent(CacheEvent.Type.EXPIRED, event.getKey(), "server"));
        }
    }
}
