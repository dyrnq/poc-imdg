# Infinispan server for the POC.
#
# The server unmarshals every key and value, so it needs the POJO class on its classpath.
# The cache configuration also allow-lists that class (see infinispan.xml).
FROM infinispan/server:16.3.3

COPY imdg-api/target/imdg-api-1.0.0-SNAPSHOT.jar /opt/infinispan/server/lib/
