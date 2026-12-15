package com.poc.imdg.api;

/** A cluster member started inside this JVM by {@link ImdgProvider#startEmbedded(ImdgOptions)}. */
public interface ImdgMember extends ImdgClient {

    /** Stable identifier of this member inside the cluster. */
    String memberId();

    /** Kills the member abruptly, without graceful shutdown or data handover. */
    void terminate();

    boolean isRunning();
}
