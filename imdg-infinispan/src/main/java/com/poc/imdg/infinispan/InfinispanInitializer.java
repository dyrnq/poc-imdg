package com.poc.imdg.infinispan;

import com.poc.imdg.api.PersonInitializer;
import org.infinispan.protostream.FileDescriptorSource;
import org.infinispan.protostream.MessageMarshaller;
import org.infinispan.protostream.SerializationContext;
import org.infinispan.protostream.SerializationContextInitializer;

import java.io.IOException;

/**
 * Registers the Protostream marshallers used inside the embedded cluster: {@code Person}
 * (the same initializer the Hot Rod client uses) and {@link LongAdderFunction}.
 *
 * <p>Infinispan 16 marshals command payloads with Protostream. A function that travels to
 * another member, such as the one of a {@code compute} call, therefore needs a registered
 * marshaller; being Serializable is no longer enough.
 */
public final class InfinispanInitializer implements SerializationContextInitializer {

    private static final String SCHEMA_NAME = "poc_infinispan.proto";

    private static final String SCHEMA = """
            syntax = "proto2";
            package com.poc.imdg.infinispan;

            message LongAdderFunction {
               optional int64 delta = 1;
            }
            """;

    private final PersonInitializer person = new PersonInitializer();

    @Override
    public void registerSchema(SerializationContext serCtx) {
        person.registerSchema(serCtx);
        serCtx.registerProtoFiles(FileDescriptorSource.fromString(SCHEMA_NAME, SCHEMA));
    }

    @Override
    public void registerMarshallers(SerializationContext serCtx) {
        person.registerMarshallers(serCtx);
        serCtx.registerMarshaller(new LongAdderMarshaller());
    }

    static final class LongAdderMarshaller implements MessageMarshaller<LongAdderFunction> {

        @Override
        public Class<? extends LongAdderFunction> getJavaClass() {
            return LongAdderFunction.class;
        }

        @Override
        public String getTypeName() {
            return LongAdderFunction.class.getName();
        }

        @Override
        public LongAdderFunction readFrom(ProtoStreamReader reader) throws IOException {
            Long delta = reader.readLong("delta");
            return new LongAdderFunction(delta == null ? 0 : delta);
        }

        @Override
        public void writeTo(ProtoStreamWriter writer, LongAdderFunction function) throws IOException {
            writer.writeLong("delta", function.delta());
        }
    }
}
