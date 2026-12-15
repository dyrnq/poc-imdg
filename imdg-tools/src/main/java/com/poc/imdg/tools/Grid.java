package com.poc.imdg.tools;

import com.poc.imdg.api.ImdgClient;
import com.poc.imdg.api.ImdgCluster;
import com.poc.imdg.api.ImdgOptions;
import com.poc.imdg.api.ImdgProvider;
import com.poc.imdg.api.Mode;

import java.util.List;

/** An opened connection: an embedded cluster plus its first member, or a remote client. */
public final class Grid implements AutoCloseable {

    private final ImdgProvider provider;
    private final ImdgCluster cluster;
    private final ImdgClient client;
    private final ImdgOptions options;

    private Grid(ImdgProvider provider, ImdgCluster cluster, ImdgClient client, ImdgOptions options) {
        this.provider = provider;
        this.cluster = cluster;
        this.client = client;
        this.options = options;
    }

    public static Grid open(Args args) {
        String vendor = args.require("--vendor");
        String mode = args.get("--mode", "embedded");
        if (!mode.equals("embedded") && !mode.equals("client")) {
            throw new IllegalArgumentException("Option --mode must be embedded or client, got '" + mode + "'");
        }
        ImdgProvider provider = ImdgProvider.get(vendor);
        // An embedded cluster lives in this JVM only, but a member of an earlier run that
        // is still shutting down would join it and break the expected member count. The
        // process id keeps the runs apart.
        String clusterName = args.get("--cluster",
                mode.equals("embedded") ? "poc-" + ProcessHandle.current().pid() : "poc");

        ImdgOptions options;
        if (mode.equals("client")) {
            List<String> addresses = args.getList("--addresses", List.of());
            if (addresses.isEmpty()) {
                throw new IllegalArgumentException("Client mode needs --addresses host:port,host:port");
            }
            options = ImdgOptions.client(clusterName, addresses);
        } else {
            options = ImdgOptions.embedded(clusterName, args.getInt("--members", 3));
        }
        options = options
                .withBackupCount(args.getInt("--backup-count", 1))
                .withNearCache(args.getBoolean("--near-cache", false))
                .withMinMembers(args.getInt("--min-members", 1));
        if (args.has("--user")) {
            options = options.withCredentials(args.get("--user", null), args.get("--password", ""));
        }

        if (mode.equals("client")) {
            return new Grid(provider, null, provider.connect(options), options);
        }
        ImdgCluster cluster = provider.startEmbedded(options);
        return new Grid(provider, cluster, cluster.first(), options);
    }

    public ImdgProvider provider() {
        return provider;
    }

    public ImdgCluster cluster() {
        return cluster;
    }

    public ImdgClient client() {
        return client;
    }

    public ImdgOptions options() {
        return options;
    }

    public Mode mode() {
        return client.mode();
    }

    @Override
    public void close() {
        if (cluster != null) {
            cluster.close();
        } else {
            client.close();
        }
    }
}
