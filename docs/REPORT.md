# Hazelcast 与 Infinispan 对比报告

本报告的每个数字都来自本仓库里的实测，原始 JSON 在 `results/`，测量方式见 `README.md`。

- 版本：Hazelcast 5.7.0、Infinispan 16.3.3，均为 Apache 2.0 开源版
- 集群：3 个节点，每份数据 2 副本，同步复制
- 形态：`embedded`（应用即成员）和 `client`（应用是瘦客户端，集群在 Docker 里）
- 基准参数：8 线程、10 万个键、值 1 KB、预热 10 s、测量 30 s、闭环模型
- 机器：4 核 / 62 GB，JDK 21；**同机上还跑着其他容器**，负载均值 6，因此绝对值有噪声。两个产品是背靠背测的，相对比较才有意义

## 结论

1. **读写各有胜负：Hazelcast 写更快，Infinispan 读更快。**
   嵌入式形态下 Hazelcast 的单条 `put` 快 34%、`putAll` 快一倍，而 Infinispan 的单条 `get` 快一倍、`getAll` 快 2.8 倍、80/20 混合负载快 27%。
2. **Infinispan 16 把更多能力从核心包拆了出去。** 嵌入式近缓存、分布式计数器、Multimap 都不在 `infinispan-core` 里了，要单独引依赖；而且开源版已经没有 Java 序列化可用（16.3 标记为 deprecated）。
3. **Hot Rod 客户端的能力明显少于嵌入式。** 没有分布式锁、没有事务、没有服务端函数、没有条目版本；条件删除 `remove(key, value)` 的实现还有缺陷，本 POC 的适配层绕了过去（见下）。
4. **两个产品杀节点都不丢数据。** 3 节点、同步备份 1 份，SIGKILL 掉一个节点后，两个产品都没有出现读写失败，也没有丢键。
5. **但 Hazelcast 的 `isClusterSafe()` 在节点刚死时会阻塞 2 分钟**，Infinispan 11 ms 就返回。这是本次 POC 里最值得注意的一个差异。
6. **开源版的功能缺口在 Hazelcast 侧更集中**：CP 子系统（线性一致锁、线性一致计数器）和 Hot Restart 都是商业版功能，Hazelcast 5.7 的成员一旦配置了 `cp-member-count > 0` 就拒绝启动。

## 一、性能

| 产品 | 形态 | 负载 | 近缓存 | ops/s | entries/s | p50 µs | p99 µs | max µs |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| hazelcast | client | get | 否 | 29,205 | 29,205 | 240 | 823 | 17,990 |
| hazelcast | client | get | 是 | 3,268,250 | 3,268,250 | 1 | 1 | 48,955 |
| hazelcast | client | getAll (100/批) | 否 | 2,509 | 250,942 | 2,888 | 7,553 | 212,468 |
| hazelcast | client | mixed 80/20 | 否 | 22,657 | 22,657 | 309 | 1,114 | 29,753 |
| hazelcast | client | put | 否 | 13,614 | 13,614 | 497 | 2,267 | 88,015 |
| hazelcast | client | putAll (100/批) | 否 | 1,222 | 122,165 | 5,956 | 19,202 | 54,493 |
| hazelcast | embedded | get | 否 | 54,221 | 54,221 | 146 | 557 | 12,026 |
| hazelcast | embedded | get | 是 | 504,131 | 504,131 | 1 | 101 | 20,169 |
| hazelcast | embedded | getAll (100/批) | 否 | 2,988 | 298,804 | 2,447 | 6,832 | 31,293 |
| hazelcast | embedded | mixed 80/20 | 否 | 42,703 | 42,703 | 177 | 707 | 37,585 |
| hazelcast | embedded | put | 否 | 28,789 | 28,789 | 239 | 983 | 37,716 |
| hazelcast | embedded | putAll (100/批) | 否 | 1,957 | 195,725 | 3,502 | 14,172 | 80,609 |
| infinispan | client | get | 否 | 49,864 | 49,864 | 135 | 544 | 14,705 |
| infinispan | client | get | 是 | 45,880 | 45,880 | 156 | 606 | 15,434 |
| infinispan | client | getAll (100/批) | 否 | 5,396 | 539,600 | 1,367 | 3,686 | 29,475 |
| infinispan | client | mixed 80/20 | 否 | 20,730 | 20,730 | 274 | 1,572 | 22,610 |
| infinispan | client | put | 否 | 7,886 | 7,886 | 832 | 3,836 | 88,932 |
| infinispan | client | putAll (100/批) | 否 | 612 | 61,234 | 8,872 | 64,815 | 337,117 |
| infinispan | embedded | get | 否 | 109,364 | 109,364 | 1 | 442 | 17,072 |
| infinispan | embedded | get | 是 | 108,170 | 108,170 | 1 | 458 | 13,435 |
| infinispan | embedded | getAll (100/批) | 否 | 8,502 | 850,186 | 830 | 2,922 | 16,990 |
| infinispan | embedded | mixed 80/20 | 否 | 54,304 | 54,304 | 2 | 742 | 26,198 |
| infinispan | embedded | put | 否 | 21,507 | 21,507 | 320 | 1,226 | 35,389 |
| infinispan | embedded | putAll (100/批) | 否 | 970 | 97,013 | 6,922 | 38,863 | 76,218 |

## 二、高可用

| 产品 | 形态 | 不可用次数 | 失败读 | 失败写 | 丢失的键 | 集群自报安全耗时 | 首次安全检查耗时 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| hazelcast | embedded | 0 | 0 | 0 | 0 | 120,026 ms | 119,017 ms |
| infinispan | embedded | 0 | 0 | 0 | 0 | 16 ms | 0 ms |

## 三、功能对比

| 能力 | hazelcast client | hazelcast embedded | infinispan client | infinispan embedded |
| --- | --- | --- | --- | --- |
| map-crud | OK | OK | OK | OK |
| map-batch | OK | OK | OK | OK |
| map-conditional | OK | OK | OK | OK |
| object-pojo | OK | OK | OK | OK |
| query-equal | OK | OK | OK | OK |
| lock-mutex | OK | OK | UNSUPPORTED | OK |
| counter-atomic | OK | OK | OK | OK |
| listener | OK | OK | OK | OK |
| cp-fenced-lock | ENTERPRISE | ENTERPRISE | - | - |
| cp-atomic-long | ENTERPRISE | ENTERPRISE | - | - |
| sql | OK | OK | - | - |
| transaction | OK | OK | UNSUPPORTED | OK |
| near-cache | OK | OK | OK | UNSUPPORTED |
| expiration | OK | OK | OK | OK |
| entry-processor | OK | OK | UNSUPPORTED | OK |
| id-generator | OK | OK | - | - |
| persistence | ENTERPRISE | ENTERPRISE | OK | OK |
| cas-by-version | - | - | OK | UNSUPPORTED |

未通过项的原始报错：

| 产品 | 形态 | 能力 | 结果 | 说明 |
| --- | --- | --- | --- | --- |
| hazelcast | client | cp-fenced-lock | ENTERPRISE | CP subsystem is an Enterprise feature. Please use the latest applicable Hazelcast Enterprise client to interact with Enterprise clusters using CP. |
| hazelcast | client | cp-atomic-long | ENTERPRISE | CP subsystem is an Enterprise feature. Please use the latest applicable Hazelcast Enterprise client to interact with Enterprise clusters using CP. |
| hazelcast | client | persistence | ENTERPRISE | Hot Restart requires Hazelcast Enterprise Edition |
| hazelcast | embedded | cp-fenced-lock | ENTERPRISE | CP subsystem is a licensed feature. Please ensure you have an Enterprise license that enables CP. |
| hazelcast | embedded | cp-atomic-long | ENTERPRISE | CP subsystem is a licensed feature. Please ensure you have an Enterprise license that enables CP. |
| hazelcast | embedded | persistence | ENTERPRISE | Hot Restart requires Hazelcast Enterprise Edition |
| infinispan | client | lock-mutex | UNSUPPORTED | Hot Rod exposes no lock API; a remote lock needs a server-side task or the Clustered Lock REST endpoint |
| infinispan | client | transaction | UNSUPPORTED | Hot Rod has no client transaction API |
| infinispan | client | entry-processor | UNSUPPORTED | Hot Rod has no entry processor; server-side compute needs a deployed task |
| infinispan | embedded | near-cache | UNSUPPORTED | Infinispan 16 has no near cache for embedded caches |
| infinispan | embedded | cas-by-version | UNSUPPORTED | only the Hot Rod client has entry versions |

## 三·一、API 重叠与独有

### 矩阵实测的统计

矩阵里一共 18 个探针。判定口径：一个能力只要在某种形态下可用就算「支持」。

| 分类 | 数量 | 明细 |
| --- | --- | --- |
| 两边都支持 | 12 | `map-crud`、`map-batch`、`map-conditional`、`object-pojo`、`query-equal`、`lock-mutex`、`counter-atomic`、`listener`、`transaction`、`near-cache`、`expiration`、`entry-processor` |
| 只有 hazelcast 有 | 2 | `sql`、`id-generator` |
| 只有 infinispan 有 | 2 | `persistence`、`cas-by-version` |
| 都没有 | 2 | `cp-fenced-lock`、`cp-atomic-long` |

### 按功能域的 API 对照

这一张是读 5.7.0 和 16.3.3 的 jar 得出的，比矩阵全，但**没有逐项实测**——矩阵里没有的能力不代表不能用，只代表这次没测。

| 功能域 | Hazelcast 5.7 | Infinispan 16.3 | 归属 |
| --- | --- | --- | --- |
| KV 缓存 | IMap | Cache / RemoteCache | 两边都有 |
| 批量读写 | putAll / getAll | putAll / getAll | 两边都有 |
| 条件写 | putIfAbsent / replace / remove(k,v) | 同名 | 两边都有 |
| 条目版本（按版本 CAS） | 无公开 API | getWithMetadata / removeWithVersion | 仅 Infinispan |
| 分布式集合 | IList / ISet / IQueue / ITopic / Ringbuffer / MultiMap | 只有 Multimap | 仅 Hazelcast |
| JCache (javax.cache) | 支持（cache-api 依赖） | 支持（独立依赖） | 两边都有 |
| 分布式锁 | IMap.lock（AP） | ClusteredLock（独立模块，可配 ownership/reliability） | 两边都有 |
| 线性一致的锁 | FencedLock（CP 子系统，企业版） | 无 | 仅 Hazelcast |
| 分布式计数器 | entry processor（AP）/ IAtomicLong（CP，企业版） | Clustered Counter（强/弱，开源可用） | 两边都有 |
| 事务 | TransactionContext | TransactionManager（悲观 / 乐观可选） | 两边都有 |
| 事件监听 | EntryListener | @Listener / @ClientListener | 两边都有 |
| 近缓存 | 成员侧 + 客户端侧 | 只有 Hot Rod 客户端 | 两边都有 |
| 过期（TTL） | put(k,v,ttl) / MapConfig | lifespan / maxIdle | 两边都有 |
| 服务端函数 | EntryProcessor | compute（需要 Protostream marshaller） | 两边都有 |
| 查询 / SQL | SQL（hazelcast-sql 模块）+ Predicates | Ickle + Hibernate Search 索引 | 两边都有 |
| 向量检索 | Vector 集合（5.5+） | 无 | 仅 Hazelcast |
| 分布式 ID | FlakeIdGenerator | 无 | 仅 Hazelcast |
| 持久化 | Hot Restart（企业版）/ MapStore | Soft Index File Store + cachestore-jdbc/sql | 两边都有 |
| 脚本 | 无 | Lua（infinispan-scripting 模块） | 仅 Infinispan |
| 服务端任务 | 无（用 EntryProcessor 代替） | infinispan-tasks 模块 | 仅 Infinispan |
| 锚定键 | 无 | anchored-keys 模块 | 仅 Infinispan |
| 流式读取 | 无 | Hot Rod streaming | 仅 Infinispan |
| 多协议接入 | 原生客户端协议 | Hot Rod + REST + RESP + Memcached | 仅 Infinispan |
| CP 子系统 | 有（企业版） | 无 | 仅 Hazelcast |
| Jet 流处理引擎 | 有（SQL 依赖它，默认关闭） | 无 | 仅 Hazelcast |

共 25 个功能域：两边都有 13 个，只有 Hazelcast 6 个，只有 Infinispan 6 个。

## 四、两个产品各自要注意的地方

### Hazelcast 5.7

- **CP 子系统是商业版功能。** 成员只要配置了 `cp-member-count > 0`（默认值就是 3），开源版直接拒绝启动：`CP subsystem is a licensed feature`。POC 里把 `cp-member-count` 设成 0，CP 子系统退化成"不安全模式"，它的数据结构还能用，但不做复制，也就没有线性一致性。
- **CP 子系统带走了两个常用能力**：线性一致的分布式锁（`FencedLock`，带 fencing token）和线性一致的计数器（`AtomicLong`）。开源版只能用 `IMap` 的锁（AP 语义，主节点挂了锁可能失效）和 entry processor（本质是在属主节点上串行执行）。
- **Hot Restart（持久化）也是商业版**，开源版配置 `hazelcast.persistence` 时会直接报错。
- **SQL 从 5.7 起拆成了独立模块** `hazelcast-sql`（Apache 2.0），主 jar 里只有 API。SQL 跑在 Jet 引擎上，而 **Jet 默认是关的**，要 `config.getJetConfig().setEnabled(true)` 或 `<jet enabled="true"/>`。
- **SQL 需要先声明映射**，否则报 `Object 'poc-objects' not found, did you forget to CREATE MAPPING?`。
- **`isClusterSafe()` 会阻塞。** 它给**每个**成员（包括刚死掉的那个）发一个 `SafeStateCheckOperation`，等的是操作调用超时（默认 120 s）。节点刚死时第一次调用会卡满 119 s 才返回 `false`，第二次调用 17 ms 就返回 `true`。
- **近缓存会让过期条目多活一段时间**：实测一个 1 s TTL 的条目，近缓存开了之后 12.3 s 才消失（客户端收到失效事件才清掉）。

### Infinispan 16.3

- **嵌入式没有近缓存。** Infinispan 16 把近缓存从核心包里拿掉了，只剩 Hot Rod 客户端的近缓存。
- **Hot Rod 客户端没有分布式锁 API。** 服务端有 `ClusteredLock`（`infinispan-clustered-lock` 模块），但客户端调不到，只能走 Clustered Lock 的 REST 端点。
- **Hot Rod 客户端没有事务。** 服务端支持悲观事务，客户端只能靠自己实现（先读版本再按版本写）。
- **`remove(key, value)` 在客户端上有缺陷。** 它用 `value.equals(metadataValue.getValue())` 比较，对 `byte[]` 是引用比较，永远不相等，所以条件删除在 Hot Rod 上永远返回 `false`。要按值删除得用 `getWithMetadata()` 拿版本号再调 `removeWithVersion(key, version)`——本 POC 的适配层就是这么绕过去的，所以表里这一项是 `OK`。
- **没有服务端函数。** entry processor 在客户端没有对应物。
- **序列化是最大的迁移成本。** 16.3 默认用 Protostream，POJO 需要一份 schema 和一个 `MessageMarshaller`（正常项目里用注解处理器生成）；`JavaSerializationMarshaller` 还能用，但已经 deprecated，官方明确说它有反序列化攻击面。
- **函数（跨节点传递的 `Serializable`）也需要 Protostream marshaller。** 光实现 `Serializable` 不够——这一点在嵌入式模式下会直接报错。
- **查询在客户端是支持的**（Ickle over Hot Rod），但服务端也要有同一份 schema。

## 五、本次没测的部分

诚实起见，下面这些没有测：

- **客户端形态的高可用场景**。工具已经写好（`scripts/ha-cluster.sh` 会 SIGKILL 掉一个容器再启动回来），但这一步要动运行中的 POC 容器，没有得到明确授权就没有执行。嵌入式形态的同一场景已经测完。
- **数据量更大时的表现**。只测了 10 万个键 × 1 KB（100 MB），没有做容量拐点测试。
- **跨机房（cross-site）复制**、滚动升级期间的读写一致性、事务隔离级别。
- **Infinispan 的集群锁 REST 端点**（只验证了 Hot Rod 客户端没有锁 API，没有验证 REST 端点能不能用）。
- **Prometheus 指标的具体内容对比**。两边都能导出指标（Hazelcast 靠镜像自带的 JMX agent，Infinispan 自带 `/metrics` 端点），但没有逐项比对指标口径。

## 六、选型建议

按本 POC 的实测结果：

- **只做键值缓存、要求简单的分布式锁**：两个产品都能做。Hazelcast 用 `IMap.lock()`，Infinispan 用 `ClusteredLock`；两者在 4 线程并发读改写下都能保证不丢更新（实测 2000/2000）。差别在于 Infinispan 的锁有 `OwnershipLevel`（节点级/实例级）和 `Reliability`（AVAILABLE/CONSISTENT）可调，Hazelcast 的 `IMap` 锁不属于 CP 子系统，没有 fencing token 这类线性一致性的保证。
- **需要线性一致的锁或计数器**：Hazelcast 要买企业版；Infinispan 的强计数器（`CounterType.UNBOUNDED_STRONG`）开源版就有。
- **要求杀节点后立刻知道集群状态**：Infinispan 的状态查询快得多；Hazelcast 这边建议不要在故障后立刻调 `isClusterSafe()`，或者把它放到后台线程里。
- **批量读写为主**：Infinispan 的 `getAll` 明显更快，Hazelcast 的 `putAll` 更快。
- **需要 SQL**：Hazelcast 5.7 要额外引 `hazelcast-sql` 并打开 Jet；Infinispan 用 Ickle，客户端也能查。
- **要持久化**：Infinispan 开源版的 soft-index file store 直接可用；Hazelcast 的 Hot Restart 要企业版。
