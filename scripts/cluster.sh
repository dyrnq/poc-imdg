#!/usr/bin/env bash
# Controls the three-node Docker cluster of one product.
#
#   scripts/cluster.sh <hazelcast|infinispan> <up|down|status|logs>
#
# up: builds the server image (the POC jars must be on the server classpath, so run
#     'mvn -B package' first) and waits until a client can use the caches.
set -euo pipefail

if [ "$#" -ne 2 ]; then
  sed -n '2,8p' "$0"
  exit 1
fi

vendor=$1
action=$2
root=$(cd "$(dirname "$0")/.." && pwd)
file="$root/docker/docker-compose.$vendor.yml"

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

case "$action" in
  up)
    cd "$root"
    docker compose -f "$file" up -d --build
    echo "Waiting for the cluster to accept a client..."
    for attempt in $(seq 1 60); do
      if "$root/scripts/run.sh" "$vendor" client features --only map-crud --out /tmp/imdg-readiness >/dev/null 2>&1; then
        echo "$vendor cluster is ready"
        exit 0
      fi
      sleep 5
    done
    echo "$vendor cluster did not become ready within 5 minutes" >&2
    docker compose -f "$file" logs --tail 50 >&2
    exit 1
    ;;
  down)
    docker compose -f "$file" down -v
    ;;
  status)
    docker compose -f "$file" ps
    ;;
  logs)
    docker compose -f "$file" logs --tail 100 -f
    ;;
  *)
    echo "Unknown action '$action' (expected up, down, status or logs)" >&2
    exit 1
    ;;
esac
