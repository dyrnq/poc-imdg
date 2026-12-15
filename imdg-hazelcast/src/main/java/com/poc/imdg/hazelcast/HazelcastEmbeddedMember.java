package com.poc.imdg.hazelcast;

import com.hazelcast.core.HazelcastInstance;
import com.poc.imdg.api.ImdgMember;
import com.poc.imdg.api.ImdgOptions;
import com.poc.imdg.api.Mode;

/** One Hazelcast member running inside this JVM. */
final class HazelcastEmbeddedMember extends HazelcastAdapter implements ImdgMember {

    HazelcastEmbeddedMember(HazelcastInstance hz, ImdgOptions options) {
        super(hz, options);
    }

    @Override
    public Mode mode() {
        return Mode.EMBEDDED;
    }

    @Override
    public String memberId() {
        return hz.getCluster().getLocalMember().getUuid().toString();
    }

    @Override
    public void terminate() {
        hz.getLifecycleService().terminate();
    }

    @Override
    public boolean isRunning() {
        return hz.getLifecycleService().isRunning();
    }

    /** Graceful shutdown: partitions are migrated away before the member leaves. */
    @Override
    public void close() {
        if (isRunning()) {
            hz.shutdown();
        }
    }

    void awaitClusterSize(int expected, long timeoutMillis) {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (hz.getCluster().getMembers().size() == expected) {
                return;
            }
            sleep(50);
        }
        throw new IllegalStateException("Cluster did not reach " + expected + " members within "
                + timeoutMillis + " ms; saw " + hz.getCluster().getMembers().size());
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
