package com.poc.imdg.tools;

import java.util.Arrays;

/** Entry point: {@code java -jar imdg-tools.jar <bench|ha|features> [options]}. */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            usage();
            System.exit(1);
        }
        String[] rest = Arrays.copyOfRange(args, 1, args.length);
        switch (args[0]) {
            case "bench" -> BenchMain.run(rest);
            case "ha" -> HaMain.run(rest);
            case "features" -> FeatureMatrixMain.run(rest);
            default -> {
                usage();
                System.exit(1);
            }
        }
    }

    private static void usage() {
        System.out.println("""
                Usage: java -jar imdg-tools.jar <command> [options]

                Commands:
                  bench      Throughput and latency of one workload
                  ha         Kill a member while reading and writing, then verify the data
                  features   Run the capability matrix

                Common options:
                  --vendor hazelcast|infinispan      (required)
                  --mode embedded|client             (default embedded)
                  --members N                        embedded: members to start (default 3)
                  --addresses host:port,host:port    client: cluster endpoints
                  --cluster NAME                     cluster name (default poc)
                  --user NAME --password SECRET      client: Infinispan server credentials
                  --backup-count N                   synchronous backups (default 1)
                  --near-cache true|false            enable a near cache (default false)
                  --min-members N                    client: members needed to call the cluster safe
                  --out DIR                          where to write the JSON result (default results)

                bench options:
                  --workload put|get|mixed|putall|getall   (default mixed)
                  --keys N            key space (default 100000)
                  --value-size BYTES  (default 1024)
                  --threads N         (default 8)
                  --warmup SECONDS    (default 20)
                  --duration SECONDS  (default 60)
                  --read-ratio 0..1   for mixed (default 0.8)
                  --batch N           entries per putAll/getAll (default 100)
                  --strict            exit non-zero when an operation failed
                  --tag NAME          label used in the result file name

                ha options:
                  --keys N            entries to load (default 20000)
                  --value-size BYTES  (default 256)
                  --kill-member INDEX embedded: member to terminate (default last)
                  --kill-cmd COMMAND       client: shell command that kills one member
                  --restart-cmd COMMAND    client: shell command that starts it again
                  --kill-trigger PATH      client: wait for this file, then treat the kill as done
                  --restart-trigger PATH   client: wait for this file, then treat the restart as done
                  --phase-file PATH        write the current phase (populated, killed, ...) to this file
                  --restart true      embedded: start a replacement member afterwards
                  --probe-millis MS   how long to keep probing after the kill (default 30000)
                  --strict            exit non-zero when a key was lost or an operation failed
                  --tag NAME

                features options:
                  --only id1,id2      run just these probes
                  --strict           exit non-zero when a probe fails
                  --tag NAME
                """);
    }
}
