package com.poc.imdg.hazelcast;

import com.hazelcast.map.EntryProcessor;

import java.nio.ByteBuffer;
import java.util.Map;

/**
 * Adds {@code delta} to the 8-byte big-endian counter stored as the entry value.
 * Runs on the partition owner, so concurrent executions on one key are serialised there.
 */
public final class LongAdderEntryProcessor implements EntryProcessor<String, byte[], Long> {

    private static final long serialVersionUID = 1L;

    private final long delta;

    public LongAdderEntryProcessor(long delta) {
        this.delta = delta;
    }

    @Override
    public Long process(Map.Entry<String, byte[]> entry) {
        byte[] value = entry.getValue();
        long current = value == null || value.length < Long.BYTES ? 0 : ByteBuffer.wrap(value).getLong();
        long updated = current + delta;
        entry.setValue(ByteBuffer.allocate(Long.BYTES).putLong(updated).array());
        return updated;
    }
}
