#!/usr/bin/env python3
"""The API overlap section of docs/REPORT.md.

Two kinds of numbers:

1. What the capability matrix measured. Reproducible from results/, and it
   covers only the probes this POC wrote.
2. The API surface of the two products, read from the jars. Broader, but not
   measured one by one.

Usage: python3 scripts/api-overlap.py [--results results]
"""
import argparse
import glob
import json
import os
from collections import defaultdict

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# The API surface, by area. "both" means both products have it; the rest are
# the ones that only one of them has. Read from the jars of 5.7.0 and 16.3.3.
API_AREAS = [
    # (功能域, Hazelcast, Infinispan, 差异)
    ("KV 缓存", "IMap", "Cache / RemoteCache", "both"),
    ("批量读写", "putAll / getAll", "putAll / getAll", "both"),
    ("条件写", "putIfAbsent / replace / remove(k,v)", "同名", "both"),
    ("条目版本（按版本 CAS）", "无公开 API", "getWithMetadata / removeWithVersion", "infinispan"),
    ("分布式集合", "IList / ISet / IQueue / ITopic / Ringbuffer / MultiMap", "只有 Multimap", "hazelcast"),
    ("JCache (javax.cache)", "支持（cache-api 依赖）", "支持（独立依赖）", "both"),
    ("分布式锁", "IMap.lock（AP）", "ClusteredLock（独立模块，可配 ownership/reliability）", "both"),
    ("线性一致的锁", "FencedLock（CP 子系统，企业版）", "无", "hazelcast"),
    ("分布式计数器", "entry processor（AP）/ IAtomicLong（CP，企业版）", "Clustered Counter（强/弱，开源可用）", "both"),
    ("事务", "TransactionContext", "TransactionManager（悲观 / 乐观可选）", "both"),
    ("事件监听", "EntryListener", "@Listener / @ClientListener", "both"),
    ("近缓存", "成员侧 + 客户端侧", "只有 Hot Rod 客户端", "both"),
    ("过期（TTL）", "put(k,v,ttl) / MapConfig", "lifespan / maxIdle", "both"),
    ("服务端函数", "EntryProcessor", "compute（需要 Protostream marshaller）", "both"),
    ("查询 / SQL", "SQL（hazelcast-sql 模块）+ Predicates", "Ickle + Hibernate Search 索引", "both"),
    ("向量检索", "Vector 集合（5.5+）", "无", "hazelcast"),
    ("分布式 ID", "FlakeIdGenerator", "无", "hazelcast"),
    ("持久化", "Hot Restart（企业版）/ MapStore", "Soft Index File Store + cachestore-jdbc/sql", "both"),
    ("脚本", "无", "Lua（infinispan-scripting 模块）", "infinispan"),
    ("服务端任务", "无（用 EntryProcessor 代替）", "infinispan-tasks 模块", "infinispan"),
    ("锚定键", "无", "anchored-keys 模块", "infinispan"),
    ("流式读取", "无", "Hot Rod streaming", "infinispan"),
    ("多协议接入", "原生客户端协议", "Hot Rod + REST + RESP + Memcached", "infinispan"),
    ("CP 子系统", "有（企业版）", "无", "hazelcast"),
    ("Jet 流处理引擎", "有（SQL 依赖它，默认关闭）", "无", "hazelcast"),
]


def load_matrix(directory):
    """{(vendor, mode, probe): status}"""
    matrix = {}
    for path in sorted(glob.glob(os.path.join(directory, "features-*.json"))):
        with open(path) as handle:
            data = json.load(handle)
        probes = data.get("probes")
        if not isinstance(probes, list) or not probes:
            continue
        for probe in probes:
            if isinstance(probe, dict):
                matrix[(data["vendor"], data["mode"], probe["id"])] = probe["status"]
    return matrix


def matrix_stats(matrix):
    vendors = sorted({vendor for vendor, _, _ in matrix})
    probes = []
    for _, _, probe in matrix:
        if probe not in probes:
            probes.append(probe)

    def supported(probe, vendor):
        return any(status == "OK" for (v, _, p), status in matrix.items()
                   if p == probe and v == vendor)

    common, only_first, only_second, neither = [], [], [], []
    for probe in probes:
        first = supported(probe, vendors[0])
        second = supported(probe, vendors[1])
        if first and second:
            common.append(probe)
        elif first:
            only_first.append(probe)
        elif second:
            only_second.append(probe)
        else:
            neither.append(probe)
    return vendors, common, only_first, only_second, neither


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--results", default=os.path.join(HERE, "results"))
    args = parser.parse_args()

    matrix = load_matrix(args.results)
    if not matrix:
        print("No capability results in %s" % args.results)
        return 0
    vendors, common, only_first, only_second, neither = matrix_stats(matrix)

    print("### 矩阵实测的统计\n")
    print("矩阵里一共 %d 个探针。判定口径：一个能力只要在某种形态下可用就算"
          "「支持」。\n" % len({probe for _, _, probe in matrix}))
    print("| 分类 | 数量 | 明细 |")
    print("| --- | --- | --- |")
    print("| 两边都支持 | %d | %s |" % (len(common), "、".join("`%s`" % p for p in common)))
    print("| 只有 %s 有 | %d | %s |" % (vendors[0], len(only_first),
                                        "、".join("`%s`" % p for p in only_first)))
    print("| 只有 %s 有 | %d | %s |" % (vendors[1], len(only_second),
                                        "、".join("`%s`" % p for p in only_second)))
    print("| 都没有 | %d | %s |" % (len(neither), "、".join("`%s`" % p for p in neither)))
    print()

    both = [row for row in API_AREAS if row[3] == "both"]
    first = [row for row in API_AREAS if row[3] == "hazelcast"]
    second = [row for row in API_AREAS if row[3] == "infinispan"]

    print("### 按功能域的 API 对照\n")
    print("这一张是读 5.7.0 和 16.3.3 的 jar 得出的，比矩阵全，但**没有逐项实测**——"
          "矩阵里没有的能力不代表不能用，只代表这次没测。\n")
    print("| 功能域 | Hazelcast 5.7 | Infinispan 16.3 | 归属 |")
    print("| --- | --- | --- | --- |")
    for area, hz, ispn, kind in API_AREAS:
        label = {"both": "两边都有", "hazelcast": "仅 Hazelcast", "infinispan": "仅 Infinispan"}[kind]
        print("| %s | %s | %s | %s |" % (area, hz, ispn, label))
    print()
    print("共 %d 个功能域：两边都有 %d 个，只有 Hazelcast %d 个，只有 Infinispan %d 个。"
          % (len(API_AREAS), len(both), len(first), len(second)))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
