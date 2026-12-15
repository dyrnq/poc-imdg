package com.poc.imdg.tools;

import com.poc.imdg.api.EnterpriseFeatureException;
import com.poc.imdg.api.FeatureProbe;
import com.poc.imdg.api.ImdgClient;
import com.poc.imdg.api.ImdgCluster;
import com.poc.imdg.api.ImdgOptions;
import com.poc.imdg.api.ProbeContext;
import com.poc.imdg.api.ProbeResult;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Runs every capability probe against one product in one mode and prints the matrix. */
public final class FeatureMatrixMain {

    private FeatureMatrixMain() {
    }

    public static void run(String[] argv) throws Exception {
        Args args = Args.parse(argv);
        Set<String> only = new HashSet<>(args.getList("--only", List.of()));
        String tag = args.get("--tag", "run");
        Path out = Path.of(args.get("--out", "results"));
        // In CI a probe that fails is a regression; UNSUPPORTED and ENTERPRISE are facts
        // about the product, not failures of the run.
        boolean strict = args.getBoolean("--strict", false);

        try (Grid grid = Grid.open(args)) {
            ImdgClient client = grid.client();
            System.out.println("Grid: " + client.describe());
            System.out.println();

            ProbeContext context = new ProbeContext() {
                @Override
                public ImdgClient client() {
                    return grid.client();
                }

                @Override
                public ImdgCluster cluster() {
                    return grid.cluster();
                }

                @Override
                public ImdgOptions options() {
                    return grid.options();
                }

                @Override
                public <T> T nativeHandle(Class<T> type) {
                    return grid.client().unwrap(type);
                }
            };

            List<FeatureProbe> probes = new ArrayList<>(GenericProbes.all());
            probes.addAll(grid.provider().extraProbes());

            List<ProbeResult> results = new ArrayList<>();
            List<Map<String, Object>> rows = new ArrayList<>();
            System.out.printf(Locale.ROOT, "%-17s %-13s %-9s %s%n", "PROBE", "STATUS", "TIME", "DETAIL");
            for (FeatureProbe probe : probes) {
                if (!only.isEmpty() && !only.contains(probe.id())) {
                    continue;
                }
                long start = System.nanoTime();
                ProbeResult.Status status;
                String detail;
                try {
                    detail = probe.run(context);
                    status = ProbeResult.Status.OK;
                } catch (EnterpriseFeatureException e) {
                    status = ProbeResult.Status.ENTERPRISE;
                    detail = e.getMessage();
                } catch (UnsupportedOperationException e) {
                    status = mentionsLicense(e) ? ProbeResult.Status.ENTERPRISE : ProbeResult.Status.UNSUPPORTED;
                    detail = e.getMessage();
                } catch (Exception e) {
                    status = mentionsLicense(e) ? ProbeResult.Status.ENTERPRISE : ProbeResult.Status.FAILED;
                    detail = e.getClass().getSimpleName() + ": " + e.getMessage();
                }
                long micros = (System.nanoTime() - start) / 1_000;
                results.add(new ProbeResult(probe.id(), status, detail, micros));
                System.out.printf(Locale.ROOT, "%-17s %-13s %7d ms  %s%n",
                        probe.id(), status, micros / 1_000, oneLine(detail));

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", probe.id());
                row.put("description", probe.description());
                row.put("status", status.name());
                row.put("detail", detail);
                row.put("micros", micros);
                rows.add(row);
            }

            long ok = results.stream().filter(r -> r.status() == ProbeResult.Status.OK).count();
            System.out.printf(Locale.ROOT, "%n%d of %d probes OK%n", ok, results.size());

            List<ProbeResult> failures = results.stream()
                    .filter(r -> r.status() == ProbeResult.Status.FAILED)
                    .toList();
            if (!failures.isEmpty()) {
                failures.forEach(failure -> System.out.println("FAILED: " + failure.id() + " - " + failure.detail()));
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tool", "features");
            result.put("timestamp", Instant.now().toString());
            result.put("vendor", client.vendor());
            result.put("mode", client.mode().name().toLowerCase(Locale.ROOT));
            result.put("grid", client.describe());
            result.put("nearCache", grid.options().nearCache());
            result.put("probes", rows);
            Path file = Results.write(out, "features-" + client.vendor() + "-" + result.get("mode") + "-" + tag + ".json", result);
            System.out.println("Result: " + file);

            if (strict && !failures.isEmpty()) {
                throw new IllegalStateException(failures.size() + " probes failed: "
                        + failures.stream().map(ProbeResult::id).toList());
            }
        }
    }

    /** Both products word their licence errors as "... is a licensed feature" or "... requires ... Enterprise". */
    private static boolean mentionsLicense(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage();
            if (message != null && (message.contains("licensed feature") || message.contains("Enterprise"))) {
                return true;
            }
        }
        return false;
    }

    private static String oneLine(String text) {
        if (text == null) {
            return "";
        }
        String line = text.replaceAll("\\s+", " ").trim();
        return line.length() <= 110 ? line : line.substring(0, 107) + "...";
    }
}
