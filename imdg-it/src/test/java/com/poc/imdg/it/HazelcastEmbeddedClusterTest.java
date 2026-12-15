package com.poc.imdg.it;

import com.poc.imdg.api.ImdgProvider;
import com.poc.imdg.hazelcast.HazelcastProvider;

class HazelcastEmbeddedClusterTest extends AbstractEmbeddedClusterTest {

    @Override
    protected ImdgProvider provider() {
        return new HazelcastProvider();
    }

    @Override
    protected String clusterName() {
        return "poc-test-hazelcast";
    }
}
