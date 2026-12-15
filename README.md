# poc-imdg

验证两个开源内存数据网格（IMDG）的 POC：**Hazelcast 5.7.0** 和 **Infinispan 16.3.3**（均为 Apache 2.0）。

验证三件事：

1. **性能**：吞吐量与延迟（put / get / 80-20 混合 / putAll / getAll）。
2. **高可用**：杀掉一个节点时，应用看到多长的不可用窗口、丢不丢数据、多久恢复。
3. **功能**：两个产品在嵌入式和客户端两种形态下各支持哪些能力。

实测结果见 [docs/REPORT.md](docs/REPORT.md)，里面分四块：结论、性能数据、高可用、功能矩阵与 API 重叠对照。

原始 JSON 在 `results/`，用 `python3 scripts/fill-report.py` 可以把报告里的表格重新生成一遍。

## 两种运行形态

| 形态 | 含义 | 集群在哪 |
| --- | --- | --- |
| `embedded` | 应用本身就是集群成员 | 同一个 JVM 里起 3 个成员 |
| `client` | 应用是瘦客户端 | 3 个节点的 Docker 容器集群 |

两种产品用同一套接口（`imdg-api`）和同一套工具（`imdg-tools`）测试，负载和数据完全一致。

## 环境要求

- JDK 21、Maven 3.9+
- Docker 与 Docker Compose v2（仅 `client` 形态需要）

## 构建

```bash
mvn -B package
```

产出：

- `imdg-tools/target/imdg-tools-1.0.0-SNAPSHOT.jar`：可直接运行的 fat jar
- `imdg-api/target/imdg-api-1.0.0-SNAPSHOT.jar`：服务端要的 POJO 类**和它的 Protostream 序列化器**
  （Infinispan 服务端要靠它认得 `Person`）
- `imdg-it` 里的嵌入式集群测试结果（20 个测试，两个产品各一套）

测试跑在真实的嵌入式集群上：会起 3 个成员、杀掉其中一个、再起一个回来，所以整套要两三分钟。

## 运行

### 嵌入式

```bash
scripts/run.sh hazelcast  embedded features
scripts/run.sh infinispan embedded features
scripts/run.sh hazelcast  embedded bench --workload mixed --duration 60
scripts/run.sh hazelcast  embedded ha --restart true
```

`features` 不加 `--near-cache true` 的话，近缓存那项探针会直接报「不支持」——因为它测的是"开了近缓存之后"的行为。

### Docker 集群

```bash
mvn -B package                                  # 服务端镜像要用到上面两个 jar
scripts/cluster.sh hazelcast up                  # 起 3 个节点，等客户端能连上
scripts/run.sh hazelcast client features
scripts/ha-cluster.sh hazelcast             # 杀掉 hz2，验证后再启动它
scripts/run.sh hazelcast client bench --workload get --duration 60
scripts/cluster.sh hazelcast down
```

Infinispan 把上面命令里的 `hazelcast` 换成 `infinispan`。

工具容器挂在集群的 Docker 网络里，所以客户端拿到的是成员的真实地址。`scripts/ha-cluster.sh` 从宿主机上杀节点和重启节点，工具容器只通过一个共享目录里的文件得知这两件事，因此不需要挂载 Docker socket。

### 全部跑一遍

```bash
scripts/run-all.sh 60 20      # 基准测试的测量时长和预热时长（秒）
```

结果以 JSON 写入 `results/`。跑完之后用 `python3 scripts/fill-report.py` 把表格填进 `docs/REPORT.md`。

## 持续集成

`.github/workflows/e2e.yml` 在每次推送到 `main` 和每个 PR 上跑完整的端到端验证：

| 作业 | 做什么 |
| --- | --- |
| `build` | `mvn package`，包含 `imdg-it` 里的嵌入式集群测试 |
| `e2e-embedded` | 两个产品各跑一遍功能矩阵和 HA 场景（成员在同一个 JVM 里） |
| `e2e-cluster` | 两个产品各起一个三节点 Docker 集群，跑功能矩阵、HA 场景和基准测试 |
| `summary` | 把功能矩阵和 `docs/feature-matrix-baseline.json` 的差异写进 PR 摘要 |

判定规则：

- 探针结果是 `FAILED` 就让作业失败（`features --strict`）；
- `UNSUPPORTED` 和 `ENTERPRISE` 是产品的事实，不算失败；
- 和基线相比，某项能力从 `OK` 变成失败，`scripts/check-capabilities.py` 会让作业失败；
- **HA 场景丢了键、有读写失败、或者集群没能自报安全，作业失败**（`ha --strict`）；
- **基准测试里出现任何一次失败的操作，作业失败**（`bench --strict`）。

最后两条是这个流水线存在的意义：没有它们，流水线只能证明"工具跑完了"，证明不了"产品行为是对的"——丢一半数据也会全绿。

基线在 `docs/feature-matrix-baseline.json`，用 `python3 scripts/fill-report.py --write-baseline` 重新生成——升级产品版本、想更新基线时才需要这么做。

CI 里用的机器是 GitHub 的 ubuntu runner，4 核 16 GB，比本地安静，所以绝对数值和 `results/` 里的不一样；流水线只对"能力有没有变"和"功能有没有坏"负责，不对吞吐数字负责。

## 三个工具

```bash
java -jar imdg-tools/target/imdg-tools-1.0.0-SNAPSHOT.jar <bench|ha|features> [选项]
```

- **bench**：闭环压测。每个线程一次发一个操作并记录延迟，输出 ops/s 和延迟分位数。
  加 `--strict` 时，只要有一次操作失败就以非零码退出。
- **ha**：先写入一批数据，再杀一个节点，同时持续读写，报告不可用窗口、失败次数、丢失的键和恢复时间。
  加 `--strict` 时，丢了键、有读写失败、或者集群没能自报安全，都会以非零码退出。
- **features**：逐项检查能力，输出「可用 / 不支持 / 商业版 / 失败」。加 `--strict` 时，只要有
  探针是「失败」就以非零码退出（CI 用这个判定）。

探针的判定条件都和机器快慢无关：近缓存那项不看累计计数器，只看自己这一轮有没有被近缓存服务过；
过期那项的等待上限是 5 分钟（近缓存会让条目多活几十秒）；监听器那项每个键等 3 秒。

`java -jar imdg-tools-1.0.0-SNAPSHOT.jar` 不带参数会列出全部选项。

## 目录

```
imdg-api/          统一接口：ImdgClient、ImdgCluster、功能探针
imdg-hazelcast/    Hazelcast 实现（嵌入式成员 + 客户端）
imdg-infinispan/   Infinispan 实现（嵌入式成员 + Hot Rod 客户端）
imdg-tools/        bench、ha、features 三个命令行工具
imdg-it/           两个产品共用的嵌入式集群测试
docker/            两个产品的 Compose 集群、服务端配置和镜像
scripts/           起停集群、运行工具、生成报告
results/           工具输出的 JSON
docs/              对比报告和能力基线
.github/workflows/ 端到端流水线
```

脚本一览：

| 脚本 | 作用 |
| --- | --- |
| `scripts/run.sh` | 跑一个工具（嵌入式在本机，客户端在容器里） |
| `scripts/cluster.sh` | 起停 / 查看某个产品的三节点集群 |
| `scripts/ha-cluster.sh` | 客户端形态的 HA 场景：杀掉一个容器再启动回来 |
| `scripts/run-all.sh` | 两个产品 × 两种形态全套跑一遍 |
| `scripts/fill-report.py` | 用 `results/` 重新生成 `docs/REPORT.md` 的表格 |
| `scripts/api-overlap.py` | 能力矩阵的重叠与独有统计 |
| `scripts/check-capabilities.py` | 和能力基线对比，看有没有变 |

## 两个产品的集群配置

| | Hazelcast | Infinispan |
| --- | --- | --- |
| 成员发现 | TCP，成员名 `hz1..hz3` | JGroups TCPPING，成员名 `ispn1..ispn3` |
| 数据分布 | `backup-count=1` | `owners=2` |
| 每份数据副本数 | 2 | 2 |
| 同步复制 | 是 | 是（`DIST_SYNC`） |
| 堆大小 | 每节点 1 GB | 每节点 1 GB |

容器里禁用组播，因为 Docker 默认网桥不转发组播。

POC 用的 Infinispan 账号是 `admin` / `admin`，只在这套容器里有效。

两处不显然、但改错了会直接影响结果的配置：

- **Hazelcast**：SQL 跑在 Jet 引擎上，而 5.7 默认关着 Jet，所以配置里写了 `<jet enabled="true"/>`；
  SQL 还需要先声明映射（探针里自动建）。
- **Infinispan**：客户端默认用 Protostream 序列化，所以服务端缓存的 media type 必须配成
  `application/x-protostream`，否则 POJO 反序列化会失败。

## 在同一台机器上跑两套集群

嵌入式集群和 Docker 集群可以同机共存（端口不重叠：Hazelcast 5701+、Infinispan 11222+ 和 7800+），
但要注意：

- **嵌入式集群名带进程号**（`poc-<pid>`），Docker 集群固定叫 `poc`。名字一样的话，嵌入式成员
  会去连 Docker 那三个成员，然后并成一个 6 成员的集群。
- **同机同时跑两个产品的基准测试没有意义**——4 个核被分掉，数字不可比。流水线里两个产品跑在
  不同的 runner 上，就是为了这个。

## 指标

两个产品都能把指标导出成 Prometheus 格式，但方式不同：

| | 地址 | 说明 |
| --- | --- | --- |
| Hazelcast | `http://<host>:1808{1,2,3}/metrics` | 镜像自带 `jmx_prometheus_javaagent`，通过 `PROMETHEUS_PORT` 打开 |
| Infinispan | `http://<host>:11222/metrics` | 服务端自带 `/metrics` 端点，需要 digest 认证（`admin`/`admin`） |

Hazelcast 导出的是 JMX 指标，名字形如 `com_hazelcast_Metrics_...`；Infinispan 导出的是
`infinispan_cache_container_...` 之类的标准名。两者都没有开箱即用的 Prometheus 端点，
Hazelcast 5.7 的开源 jar 里也不含 `hazelcast-prometheus` 之类的模块。

## 已知问题和没测的部分

报告里有一节专门列了"本次没测的部分"（客户端形态的 HA、容量拐点、跨机房复制等），
先看那一节再决定 POC 结论能用到什么程度。

另外两个在用之前要知道的行为：

- **Hazelcast 的 `isClusterSafe()` 在成员刚死时会阻塞约 2 分钟**——它会给每个成员（包括刚死的
  那个）发探测操作，等的是调用超时。数据本身一直可读，卡住的是状态检查。
- **Infinispan 客户端的 `remove(key, value)` 有缺陷**（对 `byte[]` 按引用比较，永远不匹配）。
  本 POC 的适配层绕过去了，所以功能矩阵里这一项是「可用」；直接用产品 API 会踩到。

`results/` 里的数字来自一台 4 核、同时跑着其它容器的机器，有噪声。两个产品是背靠背测的，
相对比较才有意义；流水线只对"能力有没有变"和"功能有没有坏"负责，不对吞吐数字负责。

### results/ 的约定

仓库里的是**本地跑的那一份**（tag `check`），流水线跑的是另一份（tag `ci`），文件名不冲突：

```
results/features-hazelcast-embedded-check.json   # 本地
results/features-hazelcast-embedded-ci.json      # CI（只在产物里）
```

CI 的产物保留 7 天，要用它替换仓库里那份就把文件下载下来放进 `results/`，再跑一次
`python3 scripts/fill-report.py`。注意两份同名并存时，报告生成器按文件名排序取最后一个，
`check` 排在 `ci` 前面，也就是本地的会被采用——想用 CI 的就先把本地的删掉。

