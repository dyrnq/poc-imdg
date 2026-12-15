package com.poc.imdg.hazelcast;

import com.hazelcast.config.Config;
import com.hazelcast.config.MapConfig;
import com.hazelcast.config.NearCacheConfig;
import com.hazelcast.config.NetworkConfig;
import com.hazelcast.config.TcpIpConfig;
import com.hazelcast.core.Hazelcast;
import com.hazelcast.core.HazelcastInstance;
import com.poc.imdg.api.ImdgCluster;
import com.poc.imdg.api.ImdgMember;
import com.poc.imdg.api.ImdgOptions;

import java.util.ArrayList;
import java.util.List;

/** Starts {@code N} Hazelcast members in this JVM, joined over TCP on the loopback interface. */
final class HazelcastEmbeddedCluster implements ImdgCluster {

    private static final long JOIN_TIMEOUT_MILLIS = 120_000;

    private final ImdgOptions options;
    private final Config config;
    private final List<HazelcastEmbeddedMember> members = new ArrayList<>();

    HazelcastEmbeddedCluster(ImdgOptions options) {
        this.options = options;
        this.config = memberConfig(options);
        for (int i = 0; i < options.members(); i++) {
            members.add(startMember());
        }
        awaitClusterSize();
        members.get(0).awaitClusterSafe(JOIN_TIMEOUT_MILLIS);
    }

    @Override
    public String vendor() {
        return "hazelcast";
    }

    @Override
    public synchronized List<ImdgMember> members() {
        return List.copyOf(members);
    }

    @Override
    public synchronized ImdgMember addMember() {
        HazelcastEmbeddedMember member = startMember();
        members.add(member);
        awaitClusterSize();
        member.awaitClusterSafe(JOIN_TIMEOUT_MILLIS);
        return member;
    }

    @Override
    public synchronized void close() {
        for (HazelcastEmbeddedMember member : members) {
            member.close();
        }
    }

    private HazelcastEmbeddedMember startMember() {
        HazelcastInstance hz = Hazelcast.newHazelcastInstance(config);
        return new HazelcastEmbeddedMember(hz, options);
    }

    private void awaitClusterSize() {
        int running = 0;
        for (HazelcastEmbeddedMember member : members) {
            if (member.isRunning()) {
                running++;
            }
        }
        members.get(0).awaitClusterSize(running, JOIN_TIMEOUT_MILLIS);
    }

    private static Config memberConfig(ImdgOptions options) {
        Config config = new Config();
        config.setClusterName(options.clusterName());
        config.setProperty("hazelcast.logging.type", "slf4j");
        config.setProperty("hazelcast.phone.home.enabled", "false");
        config.setProperty("hazelcast.diagnostics.enabled", "false");
        // SQL runs on the Jet engine, which 5.7 disables by default.
        config.getJetConfig().setEnabled(true);

        NetworkConfig network = config.getNetworkConfig();
        network.setPort(5701).setPortAutoIncrement(true);
        network.getJoin().getMulticastConfig().setEnabled(false);
        // Hazelcast does not accept a "host:from-to" port range here; list the candidate ports.
        TcpIpConfig tcpIp = network.getJoin().getTcpIpConfig().setEnabled(true);
        for (int port = 5701; port <= 5710; port++) {
            tcpIp.addMember("127.0.0.1:" + port);
        }

        MapConfig byteCache = new MapConfig(options.cacheName())
                .setBackupCount(options.backupCount())
                .setAsyncBackupCount(0);
        MapConfig objectCache = new MapConfig(options.objectCacheName())
                .setBackupCount(options.backupCount())
                .setAsyncBackupCount(0);
        if (options.nearCache()) {
            NearCacheConfig nearCache = new NearCacheConfig().setInvalidateOnChange(true);
            byteCache.setNearCacheConfig(nearCache);
            objectCache.setNearCacheConfig(nearCache);
        }
        config.addMapConfig(byteCache);
        config.addMapConfig(objectCache);
        config.addMapConfig(new MapConfig(options.cacheName() + "-counters")
                .setBackupCount(options.backupCount())
                .setAsyncBackupCount(0));

        // CP members (Raft-replicated locks and counters) are an Enterprise feature: a
        // member with cp-member-count > 0 refuses to start without a license. Zero keeps the
        // CP subsystem in "unsafe" mode, where its data structures work but are not replicated.
        config.getCPSubsystemConfig().setCPMemberCount(0);
        return config;
    }
}
