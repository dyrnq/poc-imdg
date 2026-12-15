package com.poc.imdg.hazelcast;

import com.hazelcast.client.HazelcastClient;
import com.hazelcast.client.config.ClientConfig;
import com.hazelcast.config.NearCacheConfig;
import com.hazelcast.core.HazelcastInstance;
import com.poc.imdg.api.ImdgOptions;
import com.poc.imdg.api.Mode;

/** A Hazelcast thin client connected to a separately deployed cluster. */
final class HazelcastRemoteClient extends HazelcastAdapter {

    HazelcastRemoteClient(ImdgOptions options) {
        super(newClient(options), options);
    }

    private static HazelcastInstance newClient(ImdgOptions options) {
        ClientConfig config = new ClientConfig();
        config.setClusterName(options.clusterName());
        config.getNetworkConfig().setAddresses(options.addresses());
        config.getNetworkConfig().setSmartRouting(true);
        config.getNetworkConfig().setConnectionTimeout(10_000);
        config.getConnectionStrategyConfig().getConnectionRetryConfig().setClusterConnectTimeoutMillis(60_000);
        if (options.nearCache()) {
            config.addNearCacheConfig(new NearCacheConfig(options.cacheName()).setInvalidateOnChange(true));
            config.addNearCacheConfig(new NearCacheConfig(options.objectCacheName()).setInvalidateOnChange(true));
        }
        return HazelcastClient.newHazelcastClient(config);
    }

    @Override
    public Mode mode() {
        return Mode.CLIENT;
    }

    @Override
    public void close() {
        hz.shutdown();
    }
}
