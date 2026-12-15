package com.poc.imdg.api;

/**
 * A cluster-wide lock. Reentrancy depends on the product: do not rely on nested locking.
 * Whether the lock is linearizable (survives a member failure without losing mutual
 * exclusion) also depends on the product; see the feature matrix.
 */
public interface DistributedLock extends AutoCloseable {

    /** @return {@code true} when the lock was acquired within the timeout. */
    boolean tryLock(long timeoutMillis) throws InterruptedException;

    void lock() throws InterruptedException;

    void unlock();

    /** Releases the lock if the current thread holds it; otherwise does nothing. */
    @Override
    void close();
}
