package com.poc.imdg.infinispan;

import org.infinispan.util.function.SerializableBiFunction;

import java.nio.ByteBuffer;

/**
 * Adds {@code delta} to the 8-byte big-endian counter stored as the entry value.
 *
 * <p>Infinispan runs the function on the key's owner, so other members have to unmarshall
 * it. {@link InfinispanInitializer} registers the Protostream marshaller that makes that
 * possible; the class is Serializable only because the interface requires it.
 */
public final class LongAdderFunction implements SerializableBiFunction<String, byte[], byte[]> {

    private static final long serialVersionUID = 1L;

    private final long delta;

    public LongAdderFunction(long delta) {
        this.delta = delta;
    }

    public long delta() {
        return delta;
    }

    @Override
    public byte[] apply(String key, byte[] value) {
        long current = value == null || value.length < Long.BYTES ? 0 : ByteBuffer.wrap(value).getLong();
        return ByteBuffer.allocate(Long.BYTES).putLong(current + delta).array();
    }
}
