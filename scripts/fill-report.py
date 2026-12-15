import glob, json, os, re, sys

def load(pattern):
    out = []
    for path in sorted(glob.glob("results/" + pattern)):
        with open(path) as handle:
            out.append((os.path.basename(path), json.load(handle)))
    return out

# --- benchmark table ---
labels = {"put": "put", "get": "get", "mixed": "mixed 80/20",
          "putall": "putAll (100/批)", "getall": "getAll (100/批)"}
rows = load("bench-*.json")
lines = ["| 产品 | 形态 | 负载 | 近缓存 | ops/s | entries/s | p50 µs | p99 µs | max µs |",
         "| --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
for name, data in rows:
    tag = name[len("bench-"):-len(".json")]
    prefix = data["vendor"] + "-" + data["mode"] + "-" + data["workload"] + "-"
    if tag.startswith(prefix):
        tag = tag[len(prefix):]
    lines.append("| {v} | {m} | {w} | {n} | {ops:,.0f} | {ent:,.0f} | {p50:,.0f} | {p99:,.0f} | {mx:,.0f} |".format(
        v=data["vendor"], m=data["mode"], w=labels.get(data["workload"], data["workload"]),
        n="是" if "near-cache" in tag else "否",
        ops=data["opsPerSecond"], ent=data["entriesPerSecond"],
        p50=data["p50Micros"], p99=data["p99Micros"], mx=data["maxMicros"]))
bench_table = "\n".join(lines)

# --- HA table ---
rows = load("ha-*.json")
lines = ["| 产品 | 形态 | 不可用次数 | 失败读 | 失败写 | 丢失的键 | 集群自报安全耗时 | 首次安全检查耗时 |",
         "| --- | --- | --- | --- | --- | --- | --- | --- |"]
for name, data in rows:
    lines.append("| {v} | {m} | {o} | {fr} | {fw} | {lk} | {sa:,} ms | {fc:,} ms |".format(
        v=data["vendor"], m=data["mode"], o=data["outages"], fr=data["failedReads"],
        fw=data["failedWrites"], lk=data["lostKeys"],
        sa=data.get("safeAfterMs", 0), fc=data.get("firstSafetyCheckMs", 0)))
ha_table = "\n".join(lines)

# --- feature matrix ---
def load_features(pattern):
    """The old writer emitted Java's Map.toString(); parse both formats."""
    out = []
    import re
    for path in sorted(glob.glob("results/" + pattern)):
        with open(path) as handle:
            text = handle.read()
        try:
            data = json.loads(text)
        except json.JSONDecodeError:
            data = None
        if data is None or not isinstance(data.get("probes"), list) or not data["probes"] \
                or not isinstance(data["probes"][0], dict):
            probes = []
            for pid, description, status, detail, micros in re.findall(
                    r"\{id=([^,]+), description=(.*?), status=([A-Z]+), detail=(.*?), micros=(\d+)\}", text):
                probes.append({"id": pid, "description": description, "status": status,
                               "detail": detail, "micros": int(micros)})
            grid = re.search(r'"grid": "(.*?)",', text)
            data = {"vendor": os.path.basename(path).split("-")[1],
                    "mode": os.path.basename(path).split("-")[2],
                    "grid": grid.group(1) if grid else "",
                    "probes": probes}
        out.append((os.path.basename(path), data))
    return out


rows = load_features("features-*.json")
order, by_setup = [], {}
for name, data in rows:
    key = (data["vendor"], data["mode"])
    if key not in by_setup:
        order.append(key)
    by_setup[key] = data
ids = []
for data in by_setup.values():
    for probe in data["probes"]:
        if probe["id"] not in ids:
            ids.append(probe["id"])
lines = ["| 能力 | " + " | ".join("{v} {m}".format(v=v, m=m) for v, m in order) + " |",
         "| --- | " + " | ".join("---" for _ in order) + " |"]
for probe_id in ids:
    cells = []
    for key in order:
        status = "-"
        for probe in by_setup[key]["probes"]:
            if probe["id"] == probe_id:
                status = probe["status"]
        cells.append(status)
    lines.append("| {p} | {c} |".format(p=probe_id, c=" | ".join(cells)))
feature_table = "\n".join(lines)

# --- details of the probes that did not simply pass ---
details = []
for (vendor, mode), data in by_setup.items():
    for probe in data["probes"]:
        if probe["status"] not in ("OK",):
            details.append("| {v} | {m} | {p} | {s} | {d} |".format(
                v=vendor, m=mode, p=probe["id"], s=probe["status"],
                d=probe["detail"].replace("|", "/").replace("\n", " ")[:220]))
details_table = "\n".join(details)

feature_section = (feature_table + "\n\n未通过项的原始报错：\n\n"
                   "| 产品 | 形态 | 能力 | 结果 | 说明 |\n| --- | --- | --- | --- | --- |\n"
                   + details_table)


def replace_section(text, heading, next_heading, body):
    start = text.index(heading) + len(heading)
    end = text.index(next_heading)
    return text[:start] + "\n" + body + "\n" + text[end:]


# The baseline for scripts/check-capabilities.py: {vendor|mode|probe: status}.
if "--write-baseline" in sys.argv:
    baseline = {}
    for (vendor, mode), data in by_setup.items():
        for probe in data["probes"]:
            baseline["%s|%s|%s" % (vendor, mode, probe["id"])] = probe["status"]
    with open("docs/feature-matrix-baseline.json", "w") as handle:
        json.dump(baseline, handle, indent=2, sort_keys=True)
        handle.write("\n")
    print("baseline written: docs/feature-matrix-baseline.json")

# The API overlap section, computed from the results and the jar survey.
import subprocess
overlap = subprocess.run(["python3", os.path.join(os.path.dirname(os.path.abspath(__file__)), "api-overlap.py")],
                         capture_output=True, text=True, check=True).stdout.strip()

report = open("docs/REPORT.md").read()
report = replace_section(report, "## 一、性能\n", "\n## 二、高可用", bench_table)
report = replace_section(report, "## 二、高可用\n", "\n## 三、功能对比", ha_table)
# The overlap section first: its end anchor is the next heading, so it has to be
# filled before the section above it, which ends where this one starts.
report = replace_section(report, "## 三·一、API 重叠与独有\n", "\n## 四、", overlap)
report = replace_section(report, "## 三、功能对比\n", "\n## 三·一、API 重叠与独有", feature_section)
open("docs/REPORT.md", "w").write(report)
print("report filled")
