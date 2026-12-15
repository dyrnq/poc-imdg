package com.poc.imdg.api;

import java.util.List;
import java.util.ServiceLoader;

/** Entry point of a product: starts embedded clusters and connects remote clients. */
public interface ImdgProvider {

    /** {@code "hazelcast"} or {@code "infinispan"}. */
    String vendor();

    /** Starts {@link ImdgOptions#members()} members inside this JVM. */
    ImdgCluster startEmbedded(ImdgOptions options);

    /** Connects a thin client to an already running cluster. */
    ImdgClient connect(ImdgOptions options);

    /** Product-specific probes that cannot be expressed through {@link ImdgClient}. */
    default List<FeatureProbe> extraProbes() {
        return List.of();
    }

    static ImdgProvider get(String vendor) {
        for (ImdgProvider provider : ServiceLoader.load(ImdgProvider.class)) {
            if (provider.vendor().equalsIgnoreCase(vendor)) {
                return provider;
            }
        }
        throw new IllegalArgumentException("No ImdgProvider on the classpath for vendor '" + vendor + "'");
    }
}
