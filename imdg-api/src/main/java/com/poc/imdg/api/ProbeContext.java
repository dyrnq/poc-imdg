package com.poc.imdg.api;

/** What a {@link FeatureProbe} can see. */
public interface ProbeContext {

    ImdgClient client();

    /** The embedded cluster, or {@code null} in {@link Mode#CLIENT}. */
    ImdgCluster cluster();

    ImdgOptions options();

    /**
     * The product's own handle: {@code HazelcastInstance}, {@code EmbeddedCacheManager} or
     * {@code RemoteCacheManager}.
     */
    <T> T nativeHandle(Class<T> type);
}
