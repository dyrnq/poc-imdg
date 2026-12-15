#!/usr/bin/env bash
# Runs one tool against one product.
#
#   scripts/run.sh <hazelcast|infinispan> <embedded|client> <bench|ha|features> [tool options]
#
# embedded: starts the members inside this JVM (3 by default).
# client:   runs the tool in a container on the cluster's Docker network, so the cluster
#           must be up (scripts/cluster.sh <vendor> up).
#
# Examples:
#   scripts/run.sh hazelcast embedded features
#   scripts/run.sh infinispan client bench --workload mixed --duration 60 --tag baseline
#   scripts/ha-cluster.sh hazelcast            (client-mode HA: kills and restarts hz2)
set -euo pipefail

if [ "$#" -lt 3 ]; then
  sed -n '2,14p' "$0"
  exit 1
fi

vendor=$1
mode=$2
command=$3
shift 3

root=$(cd "$(dirname "$0")/.." && pwd)
jar="$root/imdg-tools/target/imdg-tools-1.0.0-SNAPSHOT.jar"

case "$vendor" in
  hazelcast)
    addresses="hz1:5701,hz2:5701,hz3:5701"
    credentials=()
    ;;
  infinispan)
    addresses="ispn1:11222,ispn2:11222,ispn3:11222"
    credentials=(--user admin --password admin)
    ;;
  *)
    echo "Unknown vendor '$vendor' (expected hazelcast or infinispan)" >&2
    exit 1
    ;;
esac

case "$mode" in
  embedded)
    if [ ! -f "$jar" ]; then
      echo "Missing $jar; run 'mvn -B package' first" >&2
      exit 1
    fi
    cd "$root"
    exec java -Xms1g -Xmx3g -jar "$jar" "$command" --vendor "$vendor" --mode embedded "$@"
    ;;
  client)
    cd "$root"
    # --no-deps: the cluster is started by scripts/cluster.sh; without it Compose would
    # recreate the members whenever the compose file changed.
    exec docker compose -f "docker/docker-compose.$vendor.yml" --profile tools run --rm --no-deps \
      tools "$command" --vendor "$vendor" --mode client --addresses "$addresses" \
      "${credentials[@]}" "$@"
    ;;
  *)
    echo "Unknown mode '$mode' (expected embedded or client)" >&2
    exit 1
    ;;
esac
