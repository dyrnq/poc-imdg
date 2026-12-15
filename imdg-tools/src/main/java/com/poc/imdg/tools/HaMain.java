package com.poc.imdg.tools;

import com.poc.imdg.api.ImdgClient;
import com.poc.imdg.api.ImdgMember;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Kills one member while a probe keeps reading and writing, then checks the data.
 *
 * <p>What is measured, from the application's point of view:
 * <ul>
 *   <li>outages: stretches of time in which reads returned nothing or operations failed;</li>
 *   <li>lost keys: entries that were acknowledged before the kill and are gone afterwards;</li>
 *   <li>time until the cluster reports itself safe again.</li>
 * </ul>
 */
public final class HaMain {

    private static final long CLUSTER_TIMEOUT_MILLIS = 120_000;

    private HaMain() {
    }

    public static void run(String[] argv) throws Exception {
        Args args = Args.parse(argv);
        int keyCount = args.getInt("--keys", 20_000);
        int valueSize = args.getInt("--value-size", 256);
        long probeMillis = args.getLong("--probe-millis", 30_000);
        String tag = args.get("--tag", "run");
        Path out = Path.of(args.get("--out", "results"));
        // In a container the tool cannot reach Docker, so an outside script does the killing
        // and signals it by creating these files.
        String killTrigger = args.get("--kill-trigger", null);
        String restartTrigger = args.get("--restart-trigger", null);
        Path phaseFile = args.has("--phase-file") ? Path.of(args.get("--phase-file", null)) : null;
        long triggerTimeoutMillis = args.getLong("--trigger-timeout-millis", 300_000);
        // In CI the scenario has to end in a verdict, not just in a number: losing a key
        // or failing an operation while a member is down is a failure of the product.
        boolean strict = args.getBoolean("--strict", false);

        try (Grid grid = Grid.open(args)) {
            ImdgClient client = grid.client();
            List<String> before = client.members();
            System.out.println("Grid: " + client.describe());
            System.out.println("Members before: " + before);

            populate(client, keyCount, valueSize);
            System.out.printf(Locale.ROOT, "Loaded %,d keys of %,d bytes%n", keyCount, valueSize);
            writePhase(phaseFile, "populated");

            Probe probe = new Probe(client, keyCount);
            Thread probeThread = new Thread(probe, "ha-probe");
            probeThread.setDaemon(true);
            probeThread.start();
            Thread.sleep(2_000);

            long killedAt;
            String killDescription;
            if (grid.cluster() != null) {
                int index = args.getInt("--kill-member", grid.cluster().members().size() - 1);
                ImdgMember victim = grid.cluster().members().get(index);
                killDescription = "terminated member " + index + " (" + victim.memberId() + ")";
                victim.terminate();
                killedAt = System.nanoTime();
            } else if (killTrigger != null) {
                System.out.println("Waiting for the kill trigger " + killTrigger);
                awaitFile(Path.of(killTrigger), triggerTimeoutMillis);
                killedAt = System.nanoTime();
                killDescription = "external trigger " + killTrigger;
            } else {
                String command = args.require("--kill-cmd");
                runCommand(command);
                killedAt = System.nanoTime();
                killDescription = command;
            }
            System.out.println("Kill: " + killDescription);
            writePhase(phaseFile, "killed");

            // Watch the cluster from the moment of the kill, so the recovery time is the
            // real one and not the remainder of the probing window.
            SafetyWatcher safety = new SafetyWatcher(client);
            Thread safetyThread = new Thread(safety, "ha-safety");
            safetyThread.setDaemon(true);
            safetyThread.start();

            Thread.sleep(probeMillis);
            probe.stop();
            probeThread.join(10_000);
            probe.closeOpenOutage();

            safetyThread.join(CLUSTER_TIMEOUT_MILLIS + 5_000);
            boolean safe = safety.safe;
            long safeAt = safety.safeAtNanos == 0 ? System.nanoTime() : safety.safeAtNanos;
            List<String> after = client.members();
            if (!safety.timeline().isEmpty()) {
                System.out.println("Safety timeline (every second):");
                safety.timeline().forEach(line -> System.out.println("  " + line));
            }
            int missing = countMissing(client, keyCount);

            System.out.println("Members after:  " + after);
            System.out.printf(Locale.ROOT, "Outages:        %d (total %,d ms, longest %,d ms)%n",
                    probe.outages.size(), millis(probe.totalOutageNanos()), millis(probe.longestOutageNanos()));
            System.out.printf(Locale.ROOT, "Failed reads:   %,d (%,d returned no value) of %,d%n",
                    probe.failedReads, probe.missingReads, probe.reads);
            System.out.printf(Locale.ROOT, "Failed writes:  %,d of %,d%n", probe.failedWrites, probe.writes);
            String recovered = probe.lastFailureNanos == 0
                    ? "no failed operation"
                    : "last failure after " + millis(probe.lastFailureNanos - killedAt) + " ms";
            System.out.printf(Locale.ROOT, "Recovered:       %s; cluster safe after %,d ms (safe=%s)%n",
                    recovered, millis(safeAt - killedAt), safe);
            System.out.printf(Locale.ROOT, "Lost keys:      %,d of %,d%n", missing, keyCount);
            probe.errorCounts.forEach((type, count) -> System.out.println("  " + type + ": " + count));

            Long rejoinMillis = null;
            Integer missingAfterRestart = null;
            boolean restartEmbedded = args.getBoolean("--restart", false);
            String restartCommand = args.get("--restart-cmd", null);
            if (grid.cluster() != null ? restartEmbedded : restartTrigger != null || restartCommand != null) {
                writePhase(phaseFile, "awaiting-restart");
                if (grid.cluster() != null) {
                    grid.cluster().addMember();
                } else if (restartTrigger != null) {
                    System.out.println("Waiting for the restart trigger " + restartTrigger);
                    awaitFile(Path.of(restartTrigger), triggerTimeoutMillis);
                } else {
                    runCommand(restartCommand);
                }
                long restartAt = System.nanoTime();
                long deadline = restartAt + CLUSTER_TIMEOUT_MILLIS * 1_000_000L;
                while (System.nanoTime() < deadline && client.members().size() < before.size()) {
                    Thread.sleep(100);
                }
                boolean safeAgain = client.awaitClusterSafe(CLUSTER_TIMEOUT_MILLIS);
                rejoinMillis = millis(System.nanoTime() - restartAt);
                missingAfterRestart = countMissing(client, keyCount);
                System.out.printf(Locale.ROOT, "Restart:        back to %d members and safe after %,d ms (safe=%s), lost keys %,d%n",
                        client.members().size(), rejoinMillis, safeAgain, missingAfterRestart);
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tool", "ha");
            result.put("timestamp", Instant.now().toString());
            result.put("vendor", client.vendor());
            result.put("mode", client.mode().name().toLowerCase(Locale.ROOT));
            result.put("grid", client.describe());
            result.put("kill", killDescription);
            result.put("keys", keyCount);
            result.put("valueSize", valueSize);
            result.put("membersBefore", before);
            result.put("membersAfter", after);
            result.put("outages", probe.outages.size());
            result.put("outageTotalMs", millis(probe.totalOutageNanos()));
            result.put("longestOutageMs", millis(probe.longestOutageNanos()));
            result.put("reads", probe.reads);
            result.put("failedReads", probe.failedReads);
            result.put("missingReads", probe.missingReads);
            result.put("writes", probe.writes);
            result.put("failedWrites", probe.failedWrites);
            result.put("recoveredAfterMs", millis(probe.lastFailureNanos - killedAt));
            result.put("safeAfterMs", millis(safeAt - killedAt));
            result.put("safetyTimeline", safety.timeline());
            result.put("firstSafetyCheckMs", safety.firstCheckMillis);
            result.put("clusterSafe", safe);
            result.put("lostKeys", missing);
            result.put("errors", new LinkedHashMap<>(probe.errorCounts));
            result.put("restartRejoinMs", rejoinMillis);
            result.put("lostKeysAfterRestart", missingAfterRestart);
            Path file = Results.write(out, "ha-" + client.vendor() + "-" + result.get("mode") + "-" + tag + ".json", result);
            System.out.println("Result: " + file);
            writePhase(phaseFile, "done");

            if (strict) {
                List<String> problems = new ArrayList<>();
                if (missing > 0) {
                    problems.add(missing + " keys were lost");
                }
                if (probe.missingReads > 0) {
                    problems.add(probe.missingReads + " reads returned no value");
                }
                if (probe.failedReads > 0 || probe.failedWrites > 0) {
                    problems.add(probe.failedReads + " reads and " + probe.failedWrites + " writes failed");
                }
                if (!safe) {
                    problems.add("the cluster did not report itself safe again");
                }
                if (missingAfterRestart != null && missingAfterRestart > 0) {
                    problems.add(missingAfterRestart + " keys were lost after the restart");
                }
                if (!problems.isEmpty()) {
                    throw new IllegalStateException("The HA scenario failed: " + String.join("; ", problems));
                }
            }
        }
    }

    /** Lets an outside orchestrator follow the scenario through a one-line file. */
    private static void writePhase(Path phaseFile, String phase) throws IOException {
        if (phaseFile == null) {
            return;
        }
        Path temporary = phaseFile.resolveSibling(phaseFile.getFileName() + ".tmp");
        Files.writeString(temporary, phase + "\n");
        Files.move(temporary, phaseFile, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void awaitFile(Path file, long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        while (!Files.exists(file)) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("Trigger file " + file + " did not appear within "
                        + timeoutMillis + " ms");
            }
            Thread.sleep(100);
        }
    }

    private static long millis(long nanos) {
        return Math.max(0, Math.round(nanos / 1_000_000.0));
    }

    private static void populate(ImdgClient client, int keyCount, int valueSize) {
        client.clear();
        byte[] payload = new byte[valueSize];
        new Random(42).nextBytes(payload);
        for (int start = 0; start < keyCount; start += 1_000) {
            Map<String, byte[]> entries = new LinkedHashMap<>();
            for (int i = start; i < Math.min(keyCount, start + 1_000); i++) {
                entries.put("key-" + i, payload);
            }
            client.putAll(entries);
        }
    }

    private static int countMissing(ImdgClient client, int keyCount) {
        int missing = 0;
        for (int start = 0; start < keyCount; start += 500) {
            List<String> keys = new ArrayList<>();
            for (int i = start; i < Math.min(keyCount, start + 500); i++) {
                keys.add("key-" + i);
            }
            missing += keys.size() - client.getAll(keys).size();
        }
        return missing;
    }

    private static void runCommand(String command) throws Exception {
        System.out.println("Running: " + command);
        Process process = new ProcessBuilder("sh", "-c", command).inheritIO().start();
        if (!process.waitFor(2, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new IllegalStateException("Command did not finish within 2 minutes: " + command);
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException("Command failed with exit code " + process.exitValue() + ": " + command);
        }
    }

    /** Watches until the cluster reports itself safe again, one sample per second. */
    private static final class SafetyWatcher implements Runnable {

        private final ImdgClient client;
        private final long startedAt;
        private final List<String> timeline = new ArrayList<>();
        volatile boolean safe;
        volatile long safeAtNanos;
        volatile long firstCheckMillis;

        SafetyWatcher(ImdgClient client) {
            this.client = client;
            this.startedAt = System.nanoTime();
        }

        @Override
        public void run() {
            long deadline = startedAt + CLUSTER_TIMEOUT_MILLIS * 1_000_000L;
            while (System.nanoTime() < deadline) {
                boolean nowSafe;
                int members;
                long callStarted = System.nanoTime();
                try {
                    nowSafe = client.isClusterSafe();
                    members = client.members().size();
                } catch (RuntimeException e) {
                    nowSafe = false;
                    members = -1;
                }
                long callMillis = (System.nanoTime() - callStarted) / 1_000_000;
                if (firstCheckMillis == 0) {
                    firstCheckMillis = callMillis;
                }
                long elapsed = (System.nanoTime() - startedAt) / 1_000_000;
                String note = callMillis > 500 ? ", the check itself blocked " + callMillis + " ms" : "";
                if (nowSafe) {
                    safe = true;
                    safeAtNanos = System.nanoTime();
                    timeline.add(elapsed + " ms: safe, members=" + members + note);
                    return;
                }
                timeline.add(elapsed + " ms: unsafe, members=" + members + note);
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        synchronized List<String> timeline() {
            return List.copyOf(timeline);
        }
    }

    /** One thread that keeps reading sample keys and rewriting a marker key. */
    private static final class Probe implements Runnable {

        private static final int READS_PER_ITERATION = 8;

        private final ImdgClient client;
        private final int keyCount;
        private final AtomicBoolean running = new AtomicBoolean(true);
        private final List<long[]> outages = new ArrayList<>();
        private final Map<String, Integer> errorCounts = new HashMap<>();

        private long reads;
        private long failedReads;
        private long missingReads;
        private long writes;
        private long failedWrites;
        private long openOutageStart = -1;
        private long lastFailureNanos = 0;

        Probe(ImdgClient client, int keyCount) {
            this.client = client;
            this.keyCount = keyCount;
        }

        void stop() {
            running.set(false);
        }

        @Override
        public void run() {
            long sample = 0;
            long marker = 0;
            while (running.get()) {
                long iterationStart = System.nanoTime();
                boolean ok = true;
                for (int i = 0; i < READS_PER_ITERATION; i++) {
                    String key = "key-" + ((sample++ * 7919L) % keyCount);
                    try {
                        byte[] value = client.get(key);
                        reads++;
                        if (value == null) {
                            missingReads++;
                            ok = false;
                        }
                    } catch (RuntimeException e) {
                        failedReads++;
                        ok = false;
                        count(e);
                    }
                }
                try {
                    client.put("ha-marker", ByteBuffer.allocate(Long.BYTES).putLong(++marker).array());
                    writes++;
                } catch (RuntimeException e) {
                    failedWrites++;
                    ok = false;
                    count(e);
                }
                long now = System.nanoTime();
                synchronized (this) {
                    if (!ok) {
                        if (openOutageStart < 0) {
                            openOutageStart = iterationStart;
                        }
                        lastFailureNanos = now;
                    } else if (openOutageStart >= 0) {
                        outages.add(new long[]{openOutageStart, now});
                        openOutageStart = -1;
                    }
                }
                try {
                    Thread.sleep(2);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        /** Records an outage that was still open when the probe was stopped. */
        synchronized void closeOpenOutage() {
            if (openOutageStart >= 0) {
                outages.add(new long[]{openOutageStart, System.nanoTime()});
                openOutageStart = -1;
            }
        }

        synchronized long totalOutageNanos() {
            return outages.stream().mapToLong(outage -> outage[1] - outage[0]).sum();
        }

        synchronized long longestOutageNanos() {
            return outages.stream().mapToLong(outage -> outage[1] - outage[0]).max().orElse(0);
        }

        private synchronized void count(RuntimeException e) {
            String type = e.getClass().getSimpleName();
            errorCounts.merge(type, 1, Integer::sum);
        }
    }
}
