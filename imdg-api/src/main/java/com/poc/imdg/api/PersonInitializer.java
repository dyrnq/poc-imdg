package com.poc.imdg.api;

import org.infinispan.protostream.FileDescriptorSource;
import org.infinispan.protostream.MessageMarshaller;
import org.infinispan.protostream.SerializationContext;
import org.infinispan.protostream.SerializationContextInitializer;

import java.io.IOException;

/**
 * Lets Infinispan's Protostream marshaller handle {@link Person}.
 *
 * <p>Infinispan 16 clients marshal with Protostream by default and no longer offer the
 * generated marshallers for arbitrary POJOs, so the schema and the marshaller are written
 * out here. A real application would generate the same code with the Protostream
 * annotation processor from {@code @ProtoField} annotations.
 *
 * <p>Only the Infinispan client uses this class; the Hazelcast side never loads it.
 */
public final class PersonInitializer implements SerializationContextInitializer {

    public static final String SCHEMA_NAME = "poc_person.proto";

    private static final String SCHEMA = """
            syntax = "proto2";
            package com.poc.imdg.api;

            message Person {
               optional string id = 1;
               optional string name = 2;
               optional string city = 3;
               optional int32 age = 4;
            }
            """;

    @Override
    public void registerSchema(SerializationContext serCtx) {
        serCtx.registerProtoFiles(FileDescriptorSource.fromString(SCHEMA_NAME, SCHEMA));
    }

    @Override
    public void registerMarshallers(SerializationContext serCtx) {
        serCtx.registerMarshaller(new PersonMarshaller());
    }

    static final class PersonMarshaller implements MessageMarshaller<Person> {

        @Override
        public Class<? extends Person> getJavaClass() {
            return Person.class;
        }

        @Override
        public String getTypeName() {
            return Person.class.getName();
        }

        @Override
        public Person readFrom(ProtoStreamReader reader) throws IOException {
            String id = reader.readString("id");
            String name = reader.readString("name");
            String city = reader.readString("city");
            Integer age = reader.readInt("age");
            return new Person(id, name, city, age == null ? 0 : age);
        }

        @Override
        public void writeTo(ProtoStreamWriter writer, Person person) throws IOException {
            writer.writeString("id", person.getId());
            writer.writeString("name", person.getName());
            writer.writeString("city", person.getCity());
            writer.writeInt("age", person.getAge());
        }
    }
}
