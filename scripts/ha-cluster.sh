#!/usr/bin/env bash
# Runs the HA scenario against the Docker cluster.
#
# The tool runs in a container on the cluster network; this script kills and restarts one
# member from the host and tells the tool through files in a shared directory. That keeps
# the Docker socket out of the tool container.
#
#   scripts/ha-cluster.sh <hazelcast|infinispan> [ha options]
set -euo pipefail

if [ "$#" -lt 1 ]; then
  sed -n '2,9p' "$0"
  exit 1
fi

vendor=$1
shift
root=$(cd "$(dirname "$0")/.." && pwd)
file="$root/docker/docker-compose.$vendor.yml"

case "$vendor" in
  hazelcast)
    addresses="hz1:5701,hz2:5701,hz3:5701"
    credentials=()
    victim_service=hz2
    ;;
  infinispan)
    addresses="ispn1:11222,ispn2:11222,ispn3:11222"
    credentials=(--user admin --password admin)
    victim_service=ispn2
    ;;
  *)
    echo "Unknown vendor '$vendor' (expected hazelcast or infinispan)" >&2
    exit 1
    ;;
esac

name="poc-imdg-ha-$vendor"
state=$(mktemp -d)
cleanup() {
  docker rm -f "$name" >/dev/null 2>&1 || true
  rm -rf "$state"
}
trap cleanup EXIT

cd "$root"
victim=$(docker compose -f "$file" ps -q "$victim_service")
if [ -z "$victim" ]; then
  echo "Member $victim_service is not running; start the cluster first" >&2
  exit 1
fi

docker rm -f "$name" >/dev/null 2>&1 || true
docker compose -f "$file" --profile tools run -d --no-deps --name "$name" \
  -v "$state:/state" tools ha --vendor "$vendor" --mode client --addresses "$addresses" \
  "${credentials[@]}" --phase-file /state/phase --kill-trigger /state/kill \
  --restart-trigger /state/restart "$@" >/dev/null

# Waits until the tool has written the wanted phase, for at most five minutes.
wait_for_phase() {
  local wanted=$1
  for _ in $(seq 1 1200); do
    if [ "$(cat "$state/phase" 2>/dev/null)" = "$wanted" ]; then
      return 0
    fi
    if [ "$(docker inspect -f '{{.State.Running}}' "$name" 2>/dev/null)" != "true" ]; then
      echo "The HA tool stopped before reaching phase '$wanted'" >&2
      docker logs "$name" >&2
      exit 1
    fi
    sleep 0.25
  done
  echo "Timed out waiting for phase '$wanted'" >&2
  docker logs "$name" >&2
  exit 1
}

wait_for_phase populated
echo "Killing $victim_service"
docker kill "$victim" >/dev/null
touch "$state/kill"

wait_for_phase awaiting-restart
echo "Starting $victim_service again"
docker start "$victim" >/dev/null
touch "$state/restart"

wait_for_phase done
docker logs "$name"
