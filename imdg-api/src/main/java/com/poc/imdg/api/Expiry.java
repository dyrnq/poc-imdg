package com.poc.imdg.api;

import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** Shared by the expiration probes of both products. */
public final class Expiry {

    // The delay is up to a few tens of seconds when a near cache holds the entry, and it
    // depends on how busy the machine is. Five minutes leaves room without hiding a hang.
    private static final long MAX_WAIT_NANOS = TimeUnit.SECONDS.toNanos(300);
    private static final long SLOW_NANOS = TimeUnit.SECONDS.toNanos(3);

    private Expiry() {
    }

    /**
     * Polls until an entry that was given a 1 s time-to-live has disappeared and reports
     * how long that took.
     *
     * <p>Both products expire entries lazily, and a near cache is only cleaned up when the
     * owner notices the expiry and sends an event, so the delay is not a fixed number.
     *
     * @param get   reads the entry, returning {@code null} once it is gone
     * @param key   the entry to watch
     * @param start {@code System.nanoTime()} taken just before the entry was written
     */
    public static String awaitGone(Function<String, byte[]> get, String key, long start)
            throws InterruptedException {
        if (get.apply(key) == null) {
            throw new IllegalStateException("the entry was gone before its time-to-live");
        }
        long deadline = start + MAX_WAIT_NANOS;
        while (System.nanoTime() < deadline) {
            Thread.sleep(250);
            if (get.apply(key) == null) {
                long elapsed = System.nanoTime() - start;
                return elapsed > SLOW_NANOS
                        ? "gone after " + elapsed / 1_000_000 + " ms (a near cache held it past its time-to-live)"
                        : "gone after " + elapsed / 1_000_000 + " ms";
            }
        }
        throw new IllegalStateException("the entry is still present 5 minutes after its 1 s time-to-live");
    }
}
