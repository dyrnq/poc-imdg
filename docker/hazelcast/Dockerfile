# Hazelcast server for the POC.
#
# The server needs the POC classes for work it does on the member side: SQL over the POJO
# map and the entry processor. They are ordinary jars on the server classpath; nothing here
# depends on a commercial feature.
FROM hazelcast/hazelcast:5.7.0-jdk21

COPY imdg-api/target/imdg-api-1.0.0-SNAPSHOT.jar imdg-hazelcast/target/imdg-hazelcast-1.0.0-SNAPSHOT.jar /opt/hazelcast/bin/user-lib/
