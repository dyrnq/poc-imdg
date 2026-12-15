package com.poc.imdg.infinispan;

import com.poc.imdg.api.ImdgCluster;
import com.poc.imdg.api.ImdgMember;
import com.poc.imdg.api.ImdgOptions;
import com.poc.imdg.api.Person;
import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.configuration.cache.Configuration;
import org.infinispan.configuration.cache.ConfigurationBuilder;
import org.infinispan.configuration.global.GlobalConfiguration;
import org.infinispan.configuration.global.GlobalConfigurationBuilder;
import org.infinispan.manager.DefaultCacheManager;
import org.infinispan.manager.EmbeddedCacheManager;
import org.infinispan.remoting.transport.jgroups.FileJGroupsChannelConfigurator;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Starts {@code N} Infinispan members in this JVM. They find each other over JGroups/TCPPING
 * on the loopback interface, see {@code poc-jgroups-tcp.xml}.
 */
final class InfinispanEmbeddedCluster implements ImdgCluster {

    private static final long JOIN_TIMEOUT_MILLIS = 120_000;

    private final ImdgOptions options;
    private final List<InfinispanEmbeddedMember> members = new ArrayList<>();

    InfinispanEmbeddedCluster(ImdgOptions options) {
        this.options = options;
        for (int i = 0; i < options.members(); i++) {
            members.add(startMember());
        }
        awaitClusterSize();
        members.get(0).awaitClusterSafe(JOIN_TIMEOUT_MILLIS);
    }

    @Override
    public String vendor() {
        return "infinispan";
    }

    @Override
    public synchronized List<ImdgMember> members() {
        return List.copyOf(members);
    }

    @Override
    public synchronized ImdgMember addMember() {
        InfinispanEmbeddedMember member = startMember();
        members.add(member);
        awaitClusterSize();
        member.awaitClusterSafe(JOIN_TIMEOUT_MILLIS);
        return member;
    }

    @Override
    public synchronized void close() {
        for (InfinispanEmbeddedMember member : members) {
            member.close();
        }
    }

    private InfinispanEmbeddedMember startMember() {
        EmbeddedCacheManager manager = new DefaultCacheManager(globalConfiguration(options));
        Configuration cacheConfiguration = cacheConfiguration(options);
        for (String name : List.of(options.cacheName(), options.objectCacheName(), options.cacheName() + "-locks")) {
            manager.defineConfiguration(name, cacheConfiguration);
            manager.getCache(name);
        }
        return new InfinispanEmbeddedMember(manager, options);
    }

    private void awaitClusterSize() {
        int running = 0;
        for (InfinispanEmbeddedMember member : members) {
            if (member.isRunning()) {
                running++;
            }
        }
        members.get(0).awaitClusterSize(running, JOIN_TIMEOUT_MILLIS);
    }

    static GlobalConfiguration globalConfiguration(ImdgOptions options) {
        GlobalConfigurationBuilder global = GlobalConfigurationBuilder.defaultClusteredBuilder();
        global.transport().clusterName(options.clusterName()).defaultTransport().stack("poc-tcp");
        // The builder only creates the stack when it is handed a configurator; the stack
        // itself is the classpath resource poc-jgroups-tcp.xml.
        try (InputStream stack = InfinispanEmbeddedCluster.class.getResourceAsStream("/poc-jgroups-tcp.xml")) {
            if (stack == null) {
                throw new IllegalStateException("poc-jgroups-tcp.xml is missing from the classpath");
            }
            global.transport().jgroups().addStackFile("poc-tcp").fileChannelConfigurator(
                    new FileJGroupsChannelConfigurator("poc-tcp", "poc-jgroups-tcp.xml", stack, new Properties()));
        } catch (IOException e) {
            throw new IllegalStateException("Could not read the JGroups stack", e);
        }
        // Person is stored with Java serialization (the cache media type is
        // application/x-java-object), so it is the one class the members may deserialise.
        global.serialization().allowList().addClasses(Person.class.getName());
        // Functions that travel to another member are marshalled with Protostream.
        global.serialization().addContextInitializer(new InfinispanInitializer());
        // Several managers in one JVM would otherwise fight over the same JMX domain.
        global.jmx().disable();
        return global.build();
    }

    static Configuration cacheConfiguration(ImdgOptions options) {
        ConfigurationBuilder builder = new ConfigurationBuilder();
        builder.clustering().cacheMode(CacheMode.DIST_SYNC).hash().numOwners(options.backupCount() + 1);
        builder.encoding().mediaType("application/x-java-object");
        builder.statistics().enable();
        return builder.build();
    }
}
