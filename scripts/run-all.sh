#!/usr/bin/env bash
# Runs the whole POC: capability matrix, HA scenario and benchmarks, for both products,
# embedded and against the Docker cluster. Results land in results/ as JSON.
#
#   scripts/run-all.sh [duration-seconds] [warmup-seconds]
#
# The benchmark part takes roughly (duration + warmup) * 5 workloads * 4 setups.
set -euo pipefail

duration=${1:-60}
warmup=${2:-20}
root=$(cd "$(dirname "$0")/.." && pwd)
cd "$root"
mkdir -p results

for vendor in hazelcast infinispan; do
  for mode in embedded client; do
    # The client shape needs the three-node Docker cluster of that product.
    if [ "$mode" = client ]; then
      echo "=== $vendor : starting the cluster ==="
      scripts/cluster.sh "$vendor" up
    fi

    echo
    echo "=== $vendor / $mode : features ==="
    scripts/run.sh "$vendor" "$mode" features --near-cache true --tag matrix

    echo
    echo "=== $vendor / $mode : ha ==="
    if [ "$mode" = embedded ]; then
      scripts/run.sh "$vendor" embedded ha --restart true --tag node-kill
    else
      scripts/ha-cluster.sh "$vendor" --tag node-kill
    fi

    echo
    echo "=== $vendor / $mode : bench ==="
    for workload in put get mixed putall getall; do
      scripts/run.sh "$vendor" "$mode" bench --workload "$workload" \
        --duration "$duration" --warmup "$warmup" --tag baseline
    done
    scripts/run.sh "$vendor" "$mode" bench --workload get --near-cache true \
      --duration "$duration" --warmup "$warmup" --tag near-cache

    if [ "$mode" = client ]; then
      echo "=== $vendor : stopping the cluster ==="
      scripts/cluster.sh "$vendor" down
    fi
  done
done

echo
echo "All results are in $root/results"
