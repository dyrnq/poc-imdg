package com.poc.imdg.it;

import com.poc.imdg.api.ImdgProvider;
import com.poc.imdg.infinispan.InfinispanProvider;

class InfinispanEmbeddedClusterTest extends AbstractEmbeddedClusterTest {

    @Override
    protected ImdgProvider provider() {
        return new InfinispanProvider();
    }

    @Override
    protected String clusterName() {
        return "poc-test-infinispan";
    }
}
