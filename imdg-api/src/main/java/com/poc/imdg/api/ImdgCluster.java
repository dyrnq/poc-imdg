package com.poc.imdg.api;

import java.util.List;

/** An embedded cluster: several members started in this JVM. */
public interface ImdgCluster extends AutoCloseable {

    String vendor();

    /** The members in start order. The first one is the "application" member. */
    List<ImdgMember> members();

    default ImdgMember first() {
        return members().get(0);
    }

    /** Starts one more member and joins it to the cluster. */
    ImdgMember addMember();

    /** Terminates every member that is still running. */
    @Override
    void close();
}
