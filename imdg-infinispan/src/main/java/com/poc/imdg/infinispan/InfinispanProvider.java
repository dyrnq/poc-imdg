package com.poc.imdg.infinispan;

import com.poc.imdg.api.FeatureProbe;
import com.poc.imdg.api.ImdgClient;
import com.poc.imdg.api.ImdgCluster;
import com.poc.imdg.api.ImdgOptions;
import com.poc.imdg.api.ImdgProvider;

import java.util.List;

public final class InfinispanProvider implements ImdgProvider {

    @Override
    public String vendor() {
        return "infinispan";
    }

    @Override
    public ImdgCluster startEmbedded(ImdgOptions options) {
        return new InfinispanEmbeddedCluster(options);
    }

    @Override
    public ImdgClient connect(ImdgOptions options) {
        return new InfinispanRemoteClient(options);
    }

    @Override
    public List<FeatureProbe> extraProbes() {
        return InfinispanProbes.all();
    }
}
