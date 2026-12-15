package com.poc.imdg.api;

import java.util.List;

/**
 * Connection and topology settings shared by both products.
 *
 * @param clusterName     cluster / cache-container name
 * @param addresses       {@code host:port} list used in {@link Mode#CLIENT}
 * @param members         number of members to start in {@link Mode#EMBEDDED}
 * @param cacheName       name of the byte[] cache
 * @param objectCacheName name of the POJO cache used by queries
 * @param backupCount     synchronous backups per entry (1 = two copies of every entry)
 * @param nearCache       whether to enable a near cache on the application side
 * @param username        remote authentication (Infinispan server); may be {@code null}
 * @param password        remote authentication (Infinispan server); may be {@code null}
 * @param minMembers      cluster size below which {@link ImdgClient#isClusterSafe()} is false
 *                        for products that cannot report rebalance state to a client
 */
public record ImdgOptions(
        String clusterName,
        List<String> addresses,
        int members,
        String cacheName,
        String objectCacheName,
        int backupCount,
        boolean nearCache,
        String username,
        String password,
        int minMembers) {

    public static ImdgOptions embedded(String clusterName, int members) {
        return new ImdgOptions(clusterName, List.of(), members, "poc-cache", "poc-objects",
                1, false, null, null, 1);
    }

    public static ImdgOptions client(String clusterName, List<String> addresses) {
        return new ImdgOptions(clusterName, addresses, 0, "poc-cache", "poc-objects",
                1, false, null, null, 1);
    }

    public ImdgOptions withNearCache(boolean value) {
        return new ImdgOptions(clusterName, addresses, members, cacheName, objectCacheName,
                backupCount, value, username, password, minMembers);
    }

    public ImdgOptions withBackupCount(int value) {
        return new ImdgOptions(clusterName, addresses, members, cacheName, objectCacheName,
                value, nearCache, username, password, minMembers);
    }

    public ImdgOptions withMembers(int value) {
        return new ImdgOptions(clusterName, addresses, value, cacheName, objectCacheName,
                backupCount, nearCache, username, password, minMembers);
    }

    public ImdgOptions withCredentials(String user, String pass) {
        return new ImdgOptions(clusterName, addresses, members, cacheName, objectCacheName,
                backupCount, nearCache, user, pass, minMembers);
    }

    public ImdgOptions withMinMembers(int value) {
        return new ImdgOptions(clusterName, addresses, members, cacheName, objectCacheName,
                backupCount, nearCache, username, password, value);
    }
}
