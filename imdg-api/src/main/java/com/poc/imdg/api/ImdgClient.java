package com.poc.imdg.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Vendor-neutral view of one in-memory data grid member or client.
 *
 * <p>Every operation is blocking. Methods that a product does not support in the
 * current mode (embedded / client) throw {@link UnsupportedOperationException}; the
 * feature matrix tool relies on that to report gaps.
 */
public interface ImdgClient extends AutoCloseable {

    /** {@code "hazelcast"} or {@code "infinispan"}. */
    String vendor();

    /** {@link Mode#EMBEDDED} or {@link Mode#CLIENT}. */
    Mode mode();

    /** Name of the byte[] cache this client is bound to. */
    String cacheName();

    // ------------------------------------------------------------------ map

    void put(String key, byte[] value);

    /** @return the value, or {@code null} when the key is absent. */
    byte[] get(String key);

    void putAll(Map<String, byte[]> entries);

    /** @return only the entries that exist; absent keys are omitted. */
    Map<String, byte[]> getAll(Collection<String> keys);

    /** @return {@code true} when the entry was inserted. */
    boolean putIfAbsent(String key, byte[] value);

    /** @return {@code true} when an existing entry was replaced. */
    boolean replace(String key, byte[] value);

    /** @return {@code true} when the entry existed with exactly this value. */
    boolean remove(String key, byte[] value);

    void remove(String key);

    boolean containsKey(String key);

    long size();

    void clear();

    // --------------------------------------------------------------- objects

    /** Stores a POJO in the object cache using the product's own marshalling. */
    void putObject(String key, Object value);

    Object getObject(String key);

    /** Removes every entry of the object cache. */
    void clearObjects();

    // --------------------------------------------------------------- cluster

    /** Addresses / ids of the members that currently form the cluster. */
    List<String> members();

    /**
     * @return {@code true} when no partition migration or rebalance is in progress
     *         and every member has the data it is responsible for.
     */
    boolean isClusterSafe();

    /** Blocks until {@link #isClusterSafe()} or the timeout elapses. */
    boolean awaitClusterSafe(long timeoutMillis);

    /** @return a short description of the product version and topology. */
    String describe();

    // -------------------------------------------------------------- features

    /** A reentrant, cluster-wide lock. Not linearizable unless the product says so. */
    DistributedLock lock(String name);

    /** Atomically adds one and returns the new value. */
    long incrementAndGet(String name);

    /** Registers a listener for entry events on the byte[] cache. */
    AutoCloseable addListener(CacheEventListener listener);

    /**
     * Keys of the object cache whose {@code field} equals {@code value}.
     *
     * @throws UnsupportedOperationException when the product cannot run the query
     *         in the current mode
     */
    List<String> queryEqual(String field, String value);

    /**
     * The product's own handle: {@code HazelcastInstance}, {@code EmbeddedCacheManager} or
     * {@code RemoteCacheManager}.
     *
     * @throws UnsupportedOperationException when the handle is not of the requested type
     */
    <T> T unwrap(Class<T> type);

    @Override
    void close();
}
