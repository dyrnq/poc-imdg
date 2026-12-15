package com.poc.imdg.hazelcast;

import com.poc.imdg.api.FeatureProbe;
import com.poc.imdg.api.ImdgClient;
import com.poc.imdg.api.ImdgCluster;
import com.poc.imdg.api.ImdgOptions;
import com.poc.imdg.api.ImdgProvider;

import java.util.List;

public final class HazelcastProvider implements ImdgProvider {

    @Override
    public String vendor() {
        return "hazelcast";
    }

    @Override
    public ImdgCluster startEmbedded(ImdgOptions options) {
        return new HazelcastEmbeddedCluster(options);
    }

    @Override
    public ImdgClient connect(ImdgOptions options) {
        return new HazelcastRemoteClient(options);
    }

    @Override
    public List<FeatureProbe> extraProbes() {
        return HazelcastProbes.all();
    }
}
