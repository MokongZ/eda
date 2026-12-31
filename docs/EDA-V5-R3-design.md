# EDA V5 R3 设计基线

> 历史 R3 设计档案：P5 通用独立平台定位以 [最新 P5 验收设计](EDA-V5-P5-PLATFORM-ACCEPTANCE.md) 为准；DOORS/AirEdge 仅可选厂商兼容验证，不再是平台完成的前置条件。

# 结论与设计完成定义

当前 EDA 不是要重新起一套通用同步平台，而是把已有的获取引擎做成可运行、可验证、可交付的工程数据采集能力。最终链路必须从同一个真实数据范围的两次采集，形成不可变快照、可追溯差异、可靠交付和成功检查点。首期以用户已具备的 DOORS 9.6 场景为基准；不增加未经证实的外部系统能力，不先实现镜像库、消息总线或多节点编排。

本版是**完整设计基线（待验收）**，不是已完成的代码发布。来源：① [2026-08-27 外部工程数据集成设计](https://chatgpt.com/library?file_id=libfile_bd10461ef7988191a085282b58ddeeaa&account_id=personal)，18 节早期方案；② [2026-09-03 V5 后续讨论及用户选定的实施重点](https://chatgpt.com/c/6a8e8c6d-3fe4-83ee-a914-6c733cbb95fe)，以较新的获取边界与真实对接优先为准（未能打开 V5 原文件，依据可见讨论）；③ [EDA 当前 main，3a3008971be56dd960f4899f6b3fbf0aee35387e](https://github.com/MokongZ/eda/tree/3a3008971be56dd960f4899f6b3fbf0aee35387e)，源代码、数据库、测试。原文和仓库均未改动。

**状态：R3，第二轮独立 Review 修订候选。** R1 有 High 3、Medium 5、Low 1；R2 独立复审关闭 H2/H3、M1/M2/M4/M5、L1，仍有 H1/M3。R3 修订待复审，不能将 H1/M3 记为关闭。真实源端运行、接收侧 SDK 契约、基准性能及代码变更尚未验证。设计门禁：独立 Review 直到 High/Medium 为零才编码；代码也须独立 Review 和测试复验。缺少现有本地工作副本和最新未提交内容，不能把远端初始提交等同当前本地版本。

# 1. 目标追踪与旧方案对照

| 原始章节 | V5/现阶段目标及决策 | main 差距／验收 |
|---|---|---|
| §1 技能目标 | 通用获取能力，只读 Master→Replica | Connector 已抽象；真源和接收侧未连通；T01/T11 |
| §2 BC | 外部协议不穿透获取边界、核心领域隔离 | 通用包已建；接口版本与业务接收侧未落地；T11 |
| §3 外部隔离 | 以源实例和稳定资源身份隔离 | 类型通用；身份/批次作用域需统一；T02/T03 |
| §4 职责 | 获取、验证、变更、交付分离；映射在接收边界 | ExtractionService 过度集中；只有日志交付；T08/T11 |
| §5 模型 | DataSource / Scope / Plan / Run / Snapshot / Change / Checkpoint | 已有部分值对象及 Run；计划、来源注册配置、关系级变化缺失；T03/T04 |
| §6 接入经验 | DOORS 9.6 先完整数据垂直切片 | 仓库只提供 LocalDropConnector；真实数据与关系语义未证实；T01 |
| §7 接入方式 | 文件与 API 协议均在 connector，先一条可验证路径 | 只有文件接入；API 是否等价待实测；T13 |
| §8 同步模式 | FULL 与 INCREMENTAL 明确输入语义 | 当前 INCREMENTAL 仍按完整快照 diff，缺防误删条件；T04/T06 |
| §9 SyncPolicy | 早期默认 PASSTHROUGH / STAGED 不再是核心决策；按 capability 选提取路径 | Snapshot first 已建立；不强推镜像策略；T04/T13 |
| §10 数据库 | Run/Checkpoint/Snapshot/Change/Audit 作为核心持久化 | 五表已存在；缺约束/版本/幂等、原子推进；T05/T08/T09 |
| §11 Master/Replica | 只读源、内部接收侧拥有其读模型 | 未发现反向写接口，需权限验证；T11 |
| §12 ACL | 映射通过独立接收边界 | DeliveryPort 仅日志，未实现真实映射与回执；T11 |
| §13 内部交付 | 先接收接口，后续事件适配 | 仅 LoggingDelivery；待真实契约；T08/T11 |
| §14 生产架构 | 单实例可靠闭环先行、按证据扩展 | 缺恢复、队列上限、观测；T09/T10/T12 |
| §15 分层 | Connector/Extractor、内部领域接收与 EDA 不直接跨库 | 包骨架存在，接口需收敛；T11 |
| §16 演进 | 新来源只加 adapter，先单一真实案例 | 只实现 drop，第二接入应不改核心流程；T13 |
| §17 原则 | 保留稳定身份、单向、快照、差分、checkpoint on success | 关键实现尚未闭环；T01–T13 |
| §18 待决策 | 来源类型字符串；接收领域模型待契约；镜像延后；先直连；变更存稳定身份 | 决策见 §9，不假定真实接收侧字段 |

T01–T13 为后文验收项。旧方案的镜像表、同步引擎命名、双策略和事件总线仅保留为历史及后续扩展背景。

# 2. 现状精确诊断（静态审阅）

- **G01，获取和计划**：`DataSourceConnector` 有 start/getStatus/retrieve/cancel，`ExtractionService.extractAndRetrieve()` 轮询无超时，重建请求时固定 MANUAL；没有持久化远端任务句柄或计划版本。当前所有调度主要指向一个默认数据源与 scope（application.yml）。

- **G02，文件批次绑定**：上传将 ZIP 展开到共用 drop 目录并覆盖文件；自动触发仅传 scope；LocalDropConnector 根据目录修改时间挑最新匹配，无法保证取到该次上传，同 scope 多批可能取错或重复。

- **G03，不可变快照**：LocalSnapshotStore 以 batchId 作目录名，读取已有指纹后仍执行覆盖式 copy；非原子写，可见半成品；快照 ID 未按源实例/范围隔离；元数据校验仅 count，缺完整性与唯一性检查。

- **G04，流式差分**：SnapshotDiffDetector 双指针本身可流式；但 LocalSnapshotStore.resources() 装载所有分片并全排序；ExtractionService 累积全量 changes，DeliveryPort 接 List，MybatisChangeRepository 逐条插入。整体空间复杂度不是流式。

- **G05，身份与关系**：差分身份只有 containerKey + externalId；需要明确 resourceType 及 source instance/scope 的约束。内容哈希包含关系，但只发 RESOURCE 变化；未产生独立关系新增/删除。哈希拼接需要无歧义的规范化编码。

- **G06，checkpoint 可靠性**：findBy 后写 RUNNING 非同一原子占有，README 声称 optimistic lock 但 schema/repository 无 version 或 CAS；queued run/replay 并行及进程崩溃可造成重复或永久 RUNNING。run SUCCEEDED 与 checkpoint 更新独立；失败时可能已交付。

- **G07，回放和基线**：replay 使用当前成功快照作前态，未锁定原差分输入；重复写 external_change 没有稳定事件键；删除历史快照解绑 checkpoint 后首次空基线会发 CREATE。README 的“zero false CREATE floods”与 ExtractionServiceTest 期望重新全量 CREATE 不一致。

- **G08，交付**：DeliveryPort.deliver(run,List) 无幂等回执、分页、消费边界；LoggingDelivery 仅日志，不能算真实下游成功。

- **G09，投产运维**：固定两个线程、不限等待队列；数据库使用 CREATE TABLE IF NOT EXISTS 不具备升级版本控制；无真实 PostgreSQL 故障测试、恢复流程和有界压测证据。

这些是代码行为推断，并非已经发生的生产故障。

# 3. 目标架构与模块职责

```mermaid
flowchart TD
  A[Manual / Scheduler / Drop] --> B[Acquisition API]
  B --> C[Plan resolver + durable Run]
  C --> D[Connector / Extractor]
  D --> E[Validated immutable Snapshot]
  E --> F[Streaming Diff]
  F --> G[Durable change batches]
  G --> H[Delivery Port]
  H --> I[Receiver ACL / internal SDK]
  I --> J[Delivery receipt]
  J --> K[Commit checkpoint + run]
  K --> C
```

架构保持模块化单体；核心不依赖具体外部协议、内部领域实现及 UI。源端只读，接收侧拥有内部数据。分层及替换契约：

| 模块 | 保留/演进职责 |
|---|---|
| acquisition | 手动、定时、上传统一触发，幂等受理、审计、调度资格 |
| planning | SourceDefinition + Scope + Capability → 不可变 ExtractionPlan；记录实际模式、版本、基线与交付目标 |
| connector | 建立只读连接、身份及查询权限，声明可验证 capability；不做内部领域写入 |
| extractor | 按计划生成完整包或显式增量包；返回来源游标/版本、完成标记 |
| snapshot | 分批校验、标准化、原子提交、不可变读取、引用与生命周期 |
| diff | 确定性的资源与关系差分、写变更批；无下游副作用 |
| delivery | 从已提交批次流式读取，调用接收接口；持久化回执和重试 |
| checkpoint | 原子占有、恢复、推进与释放；确保单 scope 同时一个有效 owner |
| persistence | 运行、快照、差分及回执、基线、审计、迁移 |
| api/ops | 查询、分页、重试、取消、显式重建、指标、安全配置 |

模块之间传数据契约而非 mapper entity。下游通过适配实现现有 DeliveryPort 的演进接口；接收侧 ACL 将通用对象转换为内部自身类型，不允许 EDA 写内部领域表。

# 4. 领域、标识及计划契约

**SourceDefinition**：sourceInstanceId（现 dataSourceId、稳定且唯一）、sourceSystem（字符串）、accessMode、connectorRef、配置版本、只读凭据引用、allowedScopes、capability、deliveryTargetRef。不得记录明文秘密。多个访问路径可以关联同一源实例，但基线默认按 accessMode 隔离，只有经过同一范围语义/身份一致性验证，才允许显式迁移基线。

**Scope**：scopeKey 是稳定业务范围标识；scopeDescriptor 为规范化范围（源对象范围、过滤条件、资源种类、排除项）；scopeFingerprint 是规范化描述哈希。资源 identity 是 sourceInstanceId + containerKey + resourceType + externalId；范围不是资源身份。定义稳定的交付 lane = (sourceInstanceId, scopeKey, deliveryTargetId)，配置 generation 不进入 lane 身份；同一 target、同一 source 的多个启用范围首期**禁止重叠**，由注册时显式范围清单和 overlap 校验；无法证明不相交则拒绝启用第二个范围。不同目标的独立 lane 可并行且拥有独立 checkpoint、回执。

**ExtractionPlan**：planId/version、sourceInstanceId、scopeKey、scopeFingerprint、configRevision、mappingContractId/version、deliveryTargetId、baselineGeneration、requestedType、effectiveType、inputSemantics、baselineSnapshotId/cursor、sourceRevision（可选）、trigger/requestId、超时与批次限制。受理时冻结配置；worker 占有 lane 后才锁定成功基线。若队列中配置已变化，则取消陈旧计划且不交付，显式按新配置重新受理。已有未决逻辑批次及其冻结前态绝不能被重新规划或越过。

**Run**：runId、planRef、lane、logicalBatchId、laneSequence、state、phase、attempt、leaseGeneration、activeTaskRef、snapshotRef、pinnedPreviousSnapshotRef、变更统计、错误代码、开始/结束时间。一次逻辑批次按 laneSequence 唯一，失败 takeover/replay 仍使用同一 logicalBatchId、sequence 与 eventId，只增加 attempt 和 fencing epoch。仅未产生下游副作用且已得到确定撤销结果的批次可安全终止；其余占住 lane 等待恢复或对账。

**Snapshot**：不可变 snapshotId、sourceInstance/scopeFingerprint、inputSemantics、schemaVersion、manifest/checksum、资源数/关系数、来源游标/读取时点、完成标记、存储引用、createdAt。完整包语义是该范围在一致性边界内所有当前资源；显式增量不得被当作全量。

**ExternalChange**：eventId = hash(逻辑批次 ID、前后快照或游标、subject identity、动作、规范化前后哈希)，而非 attempt；subjectType RESOURCE/RELATION；CREATE/UPDATE/DELETE；ordinal、before/after hash、payloadRef、runId。目标臂需同时校验 lane、sequence、attempt fence；每逻辑变化稳定事件键。资源和关系分别记录，不因为关系变动再发冗余 RESOURCE UPDATE（除非资源自身属性/内容也变动）。

**Checkpoint**：lane 的活跃 baselineGeneration 持久化一条当前指针；其历史记录 key = (sourceInstanceId, scopeKey, deliveryTargetId, baselineGeneration)，同时存 accessMode、scopeFingerprint、configRevision、mappingContractVersion、lastCommittedSnapshot/cursor、lastCommittedBaselineSequence（仅 FINISHED 更新）；lane_state 独立 lastConsumedDeliverySequence（FINISHED 或 ABORTED 更新）、pendingLogicalBatchId、ownerRunId、leaseUntil/version/fencingEpoch、baselineState、updatedAt。lane 独立于 generation，防止配置变化绕过尚未完成的旧批次。NEW / ACTIVE / REBASELINE_REQUIRED 明确区分。

## 4.1 配置演进与范围所有权（H2）

同一 lane 只能有一个激活 generation 和一个未决逻辑批次。accessMode、scopeFingerprint、影响抽取语义的 configRevision 或 mappingContractVersion 改变时，先停止受理、清空/确定终止旧 queued request，并完成旧未决 batch；新 generation 默认 REBASELINE_REQUIRED。必须显式提交迁移记录（旧新 revision、原因、已有目标对象清单或对账报告、操作人与批准范围）。旧基线可作为迁移输入但不得自动当新配置的正确基线。映射变更必须由接收侧对照并确认全部映射结果；收窄范围不得自动删除不再属于新范围的对象。目标变更创建独立 lane，旧目标不被自动清理；新目标默认 NEW 并仅对新目标 bootstrap，旧 lane 独立封存。想要多范围覆盖同一资源，后续另设计 ownership/引用计数，首期不做。

## 4.2 规范资源及关系模型（M1）

| 对象 | Schema 最小契约 |
|---|---|
| Resource | sourceInstanceId（由可信入站上下文绑定）、containerKey、resourceType、externalId 为不可空字段；title/content/parentRef/version 可缺失或明确 null；attributes 为键→TypedValue；recordStatus ACTIVE/DELETED，仅可信显式删除可用 DELETED；关系独立构流 |
| TypedValue | type=STRING/BOOLEAN/INTEGER/DECIMAL/DATE/DATETIME/ENUM/REF/ARRAY/OBJECT；value 为对应 JSON 类型。整数任意精度且规范十进制，decimal 规范化（数值 1.0/1.00 相同，若原始精度有业务含义另存单位/精度字段），日期 ISO local date，带时区的时间统一 UTC；null 与字段缺失不同；有序数组保序，无序集合由声明的 schema 定义去重/排序；object 键字典序。未知种类保留显式 raw type 并拒绝不可解释的数据，不默默转空串。 |
| Relation | relationId（源端稳定 link ID／经证明唯一的规范身份）、sourceResourceRef、targetResourceRef（允许只有外部稳定标识）、direction、relationType、targetVersion、attributes、targetVisibility=VISIBLE/OUT_OF_SCOPE/UNKNOWN。多边同端点+同类型必须靠不同 link ID 区分；若源端不支持唯一边 ID，且无法证明规范 tuple 唯一，则该类多边 PoC 不达标，拒绝完整关系差分而非合并丢边。 |
| Canonical hash | SHA-256 over versioned canonical UTF-8 serialization；包括类型标签、null 与缺失区别、长度无歧义、排序 object keys；排除明确声明的 volatile 字段；资源 hash 不含独立关系集合，关系 hash 包含关系自身内容；未经定义的 schema 变化禁止混算。 |

关系 target 不可见不可自动视为删除：OUT_OF_SCOPE 保留外部引用且不能诱发目标资源创建/删除；UNKNOWN 必须标记不可验证，如该边属于声明的完整性范围，拒绝推进，否则按明确排除策略保留引用并审计。交付分阶段有序：资源 CREATE/UPDATE（父对象先、子对象后），关系 DELETE，关系 CREATE/UPDATE，资源 DELETE（子对象先、父对象后）；接收方若支持逻辑批原子 staging，则所有阶段在 commit 时一起可见；否则必须用可恢复的阶段序列且下游不宣称部分结果一致。资源删除前若有未处理入边或父子依赖，阻塞并对账，不能擅删其他作用域的资源或关系。二次改变目标身份的关系作为旧 edge 删除、新 edge 创建。

# 5. 执行语义：FULL、INCREMENTAL 与删除

默认原则不是猜外部增量能力，而是按照可观察 capability 选择语义：

- **FULL_SNAPSHOT**：两次相同 generation、同一可信范围的完整快照做集合差分，新增、更新、删除可由有无及哈希决定。完整性须满足 §5.1 的 coverage/completion receipt，单有 count/hash 或 complete=true 不充分；任何范围、权限、覆盖证据不匹配，均 fail closed，拒绝 DELETE、拒绝全部交付与成功水位推进。

- **SOURCE_DELTA**：只有证明游标边界、分页稳定、重复处理、删除/tombstone 可观测后可用。显式记录 upsert 和 delete，不能把未出现的其余资源判为删除；必要时由上次成功完整快照与 delta 形成新的完整逻辑快照。无可靠删除能力则保持 FULL。

- **首次建立**：无基线时全量输出 CREATE，明确 bootstrap 目的且接收侧幂等；空完整快照为合法零资源但需满足确认规则，不默认信任异常空包。

- **重建**：已存在基线但历史数据丢失，不自动洪泛 CREATE；先进入 REBASELINE_REQUIRED，显式选择从保留恢复、与接收侧对账并重建，或运营者明确授权完整重新发布。不得静默将“零变化”标为接收方已一致。

- **来源中断**：导出失败、档案不完整、访问范围改变、取消或超时一律不推进成功水位。

V5 首期保持完整采集 + 本地 diff；增量路径的能力表是验证项，不是当前事实。

## 5.1 FULL 完整性证明（M2）

每次采集形成可信 CompletionReceipt：planId/runId、sourceInstanceId、scopeFingerprint、configRevision、身份/权限版本或可验证访问范围、读边界（源 snapshot/version token，或整个读取窗口的一致性策略）、预期容器和资源/关系种类清单、已完成容器清单、逐页/分片记录数和结束标记、异常/跳过项、读取时间、schemaVersion、摘要及适配器版本。预期 vs 已完成 coverage 必须一致、分页没有空缺/重复、必须验证结束条件；显式排除项在计划内固定并审计。若来源提供一致读版本，所有读取使用同一版本且核验；若没有，则需要经验证的稳定导出窗口及开始/结束范围、权限和版本一致性证据，无法证明则不得标 FULL。事后发现权限或覆盖变化，整个 run 判失败；不得基于前后数量恰好相等放行。

外部上传只接受由已配置可信导出身份提交、与冻结 plan 对应的 receipt；服务器检查身份/范围/manifest 关联和 coverage、完整性。旧 v1 缺该证据只支持开发 fixture/non-authoritative staging，不进入生产 DELETE/成功 checkpoint 路径；空 FULL 还需可验证的来源空集合证据，不以人工将 complete 改 true 解禁。

# 6. 快照协议、流式与交付一致性

## 快照包 v1 → v2

兼容现有 metadata.json / part_N.json JSON array 作为 v1 读取适配器与测试夹具。v2 manifest 必须含 schemaVersion、batchId、sourceInstanceId、scopeFingerprint、configRevision、inputSemantics、coverage/completion receipt 引用及内容摘要、immutable source revision/一致读证明、recordCount、relationCount、parts（类型/序号/条数/字节数/SHA-256）。旧版不可提供完整性证明时不得直接进入生产成功 checkpoint（见 §5.1）。

上传解包使用每请求独立暂存目录，限制上传体积、解包实际体积、条目数、记录及单记录长度；拒绝越界路径、非允许文件、重复条目、符号链接和不完整包；仅绑定验证后的 manifest。来源批次用 requestId 精确绑定，不重新搜索“最新目录”。计算文件摘要采用流式 I/O。快照使用完整摘要及作用域复合身份，或内容 blob 与业务 snapshotRef 分表；同批同内容复用，同批变化生成新引用。完成暂存 → 原子发布 → catalog 可见；不覆盖既存快照。中间失败保留可清理的无主文件但不可成为成功基线。

## 真正流式

输入按稳定 identity 排序；无序输入作有界排序块和多趟归并。固定 fan-in（候选 16）、最多 16 个输入流+1 输出流/归并任务，其他文件句柄单独限额；每次归并用有限游标及堆、分片关闭。双路差分 O(N+M)，内存与总记录数无关。资源和关系分别做排序及差分；重复/空 identity 拒绝。旧 payload 用按有序分片索引 (identity range, fileId, recordOffset/length) 查单条或有界顺序流，不可读整份快照做 map。哈希依据 §4.2。

### 可执行资源门槛（M5，候选开发基准而非已承诺生产 SLA）

基准 profile：JVM -Xmx512m；1,000,000 资源或关系有界记录（单条最大 256 KiB，代表性 fixture 以约 1 KiB/条测），排序缓冲 ≤32 MiB（按序列化 bytes 与记录数双限额、超大单条失败）、归并 fan-in 16，单变更批最多 500 条且 ≤4 MiB，文件打开上限 64/任务，最多并行 2 个获取 worker；队列最多 100，按 source 并发 1。实际配置按真实数据调整。性能验收记录峰值 heap、RSS、GC、wall time、临时和快照磁盘量；候选阈值 peak heap ≤400 MiB 且 10 万→100 万记录经相同分片设置增加的稳定阶段 peak heap ≤25%；任何阈值不达标不得通过，只有重新测量并记录新依据才可调整。需另测试最大单条与最大 fan-in 组合，不能只测小对象。

磁盘预算：按 manifest/配置限制实际解压后大小与 file count；每 run 临时排序/快照/变更的可计量配额，启动前根据预期输入和最坏中间归并空间估算，实际写入每次累计检查；共享卷保留预留空间并做原子 quota 预占。磁盘不足、达到配额或进程 crash：关闭流、标记 run/partial set，release reservation，异步回收无引用 staging，仅保留受审计的恢复证据，禁止 READY/交付/推进 checkpoint；清理中途重启仍可重入。真实规模与网络延迟等参数由 P3 实测确认。

## 三段提交

1. 采集提交：快照确认 ready，run 固定前态引用。

2. 差分提交：按批保存到 durable change set，最终状态标记 READY（不完整差分不向接收侧交付）。差异 payload 可在受保护快照中通过稳定引用读取，删除提供旧身份和必要旧记录。

3. 交付提交：同一 lane 的未决 logicalBatchId 阻塞后续逻辑批次；按 ordinal/阶段发送，接收侧事务性检查 fencingEpoch、sequence、eventId 及 payload 摘要，严格按 §6.1 回执与完整提交。远端语义为 at-least-once + 幂等。接收最终 FINISHED 回执确定后，在单一 EDA DB 事务更新 run SUCCEEDED、checkpoint generation/lastCommittedBaselineSequence/snapshot/cursor、lane.lastConsumedDeliverySequence 并释放 pending 与 owner。ABORTED 仅消耗 lane sequence，不动成功 checkpoint/baseline。

## 6.1 下游可靠序列与恢复协议（H1）

首期同 lane 严格单未决逻辑批次（durable pendingBatch）。领取时事务性计算 nextDeliverySequence = lane.lastConsumedDeliverySequence + 1，绑定 batch/sequence/epoch，不提前增加 consumed 值。lastConsumedDeliverySequence 是已经确定 FINISHED 或 ABORTED 的最高连续交付序号，而 lastCommittedBaselineSequence 是最后一次 FINISHED 的序号，两者**必须独立**。新提交可 REQUESTED 入队但不可开始抽取/差分/交付；takeover 恢复同 batch/sequence/eventIds、增加 fencingEpoch。仅 checkpoint fencing 不足：接收侧必须对 lane 持久化 acceptedEpoch、lastConsumedDeliverySequence、lastCommittedBaselineSequence、pendingBatchId、批内 eventId/ordinal 及摘要。只有双方确认终态才释放，不可因 abort 复用 sequence。

接收协议：claim(lane, sequence, batchId, epoch, manifestDigest) 在接收端事务原子接受更高 epoch，首次 claim 必须 sequence=receiver.lastConsumedDeliverySequence+1，且无另一 pending；拒绝旧 epoch、不同 batch 或跳序；重试同一 batch 不得改变 manifest。apply(lane, sequence, batchId, epoch, ordinal, events, batchDigest) 在同一接收事务验证 epoch/sequence/payload，写业务变化及事件/批回执，重复同 digest 返回先前结果，不同 digest 409；finish 按 expectedOrdinalCount/manifestDigest 核对完整接收，在接收事务写 FINISHED 回执、推进 consumed 和 committed baseline sequence、释放 pending。重复 finish/abort/query 通过 (lane, sequence, batchId, terminalKind, digest) 查询不可变原回执，不再次变更数据；同序不同 batch/digest 或终态冲突 409。可支持 staging 原子切换；若 SDK 逐批提交，则未完成期间标记不一致且阻止后续 run，消费者不得宣称整体已同步。旧 worker 延迟到达、旧 claim 后迟到 apply/finish，都由接收端事务栅栏或 terminal ledger 拒绝；新 epoch claim 前合法提交的旧批回执由 takeover 查询，不会重复业务效果。

取消策略：已领取逻辑 batch 的 sequence 必须完成 FINISHED 或 ABORTED（不允许 gap）。尚未产生下游副作用且未 claim 的批次（如获取失败）使用 receiver.abortUnclaimed(lane, sequence, batchId, epoch, frozenPlanDigest)，接收端在同一事务确认 sequence=lastConsumed+1、无另一 pending 且该 batch 从未有业务副作用，写不可变 ABORTED tombstone 并推进 lastConsumedDeliverySequence，不需要不存在的快照/manifest。若已 claim，abortClaimed 仅在可信确定无副作用或支持的原子撤销事务后写相同终态。迟到 claim/apply/finish 对已 abort 序号一律不得送达业务。结果未知重试相同 sequence/batchId/操作摘要，或查询终态回执；接收响应丢失不等同失败。EDA 仅凭可信 ABORTED 终态回执，在单一事务记录 CANCELLED+abort receipt+lastConsumedDeliverySequence=sequence+释放 pending/owner，保留旧 lastCommittedBaselineSequence/snapshot/cursor 不动。未领取的 REQUESTED 取消无 sequence、无远端命令，直接记无副作用终态。

一旦可能有部分提交或 result unknown，不允许 cancel 当作已撤销，进入 CANCEL_PENDING/RECONCILE_REQUIRED 并持续阻塞 lane；查询已应用明细、同批恢复，或通过受支持的原子撤销/对账得到确定回执。若已 FINISHED 就接收真实 FINISHED 回执并推进 baseline。远端协议不支持（包括 abortUnclaimed、结果查询或业务事务 fence）则不能启用真实生产交付；开发桩测试仍可完成。

# 7. 状态机、持久化与恢复

### 外部状态与内部控制状态

兼容当前 API 的 ExtractionStatus：REQUESTED / EXTRACTING / SNAPSHOT_READY / DIFFING / DELIVERING / SUCCEEDED / FAILED / CANCELLED。新增 controlState（NORMAL / RETRY_WAIT / CANCEL_PENDING / RECONCILE_REQUIRED）及 durablePhase。尚未确定的取消或部分交付失败应映射外部 DELIVERING（同时标 controlState 和 errorCode），不可展示 CANCELLED 或让新 run 越过。

| 当前 phase | 允许动作 → 下一 phase | 原子不变量 |
|---|---|---|
| REQUESTED | claim → EXTRACTING；cancel → CANCELLED | 事务性绑定 lane、逻辑批次、lastConsumedDeliverySequence+1、epoch 与冻结 plan；未领取取消无序号；无 owner 不得发请求 |
| EXTRACTING | validated publish → SNAPSHOT_READY；超时/失败 → FAILED 或 RETRY_WAIT；cancel → CANCEL_PENDING | 保存源 task handle/attempt，轮询限时；关闭/取消旧句柄、等待已确认终止或隔离；迟到结果不得绑定 |
| SNAPSHOT_READY | start diff → DIFFING；cancel → CANCEL_PENDING | 固定前态和后态引用，同 generation、manifest 验证通过 |
| DIFFING | change batches 完整 → READY_DIFF（外部 DIFFING）；失败 → FAILED/RETRY_WAIT | diff set 在 READY 前不可交付；事务最终校验 ordinal/count/digest，未 READY 的 partial set 可安全删除后重建 |
| READY_DIFF | receiver claim → DELIVERING；cancel → CANCEL_PENDING | READY 集合和前后态不可修改；重启复用已提交集合，禁止改 eventId 和顺序 |
| DELIVERING | per-batch ack → DELIVERING；final receipt → SUCCEEDED；未知/部分失败 → RECONCILE_REQUIRED；cancel → CANCEL_PENDING | 远端 fence+序列+批回执；查询/重试同批；最终回执与成功水位推进在 EDA DB 同事务 |
| FAILED/RETRY_WAIT | 授权 retry/takeover → 已提交 phase（无快照则 EXTRACTING）；确定无效果的 abort → CANCELLED | 同 logicalBatch、sequence、frozen plan/source，新的 attempt+epoch；没有交付副作用时可按 §7.1 终止，不能创建新未决批次绕过 lane |
| CANCEL_PENDING/RECONCILE_REQUIRED | 已确认完全提交 → SUCCEEDED；明确无副作用或受支持撤销 → CANCELLED；否则继续恢复/人工对账 | lane blocked，旧 worker 不得推进；根据 receiver 事实选择，不猜取消成功 |
| SUCCEEDED/CANCELLED | 终态，仅查询/审计；新请求独立入队 | CANCELLED：已领取者有 ABORTED 回执且仅推进 consumed；未领取者本地 no-effect 审计、不分配序号；SUCCEEDED：FINISHED 回执同时推进 consumed 与成功 baseline。均不可再执行 |

request 入库再返回 202；按 lane FIFO 套 durable queue。幂等处理使用服务端全局 UUID requestId，与客户端提供的 idempotencyKey 完全分离。受理事务以 (principalId, operation, laneId, idempotencyKey) 唯一索引登记请求摘要及关联的全局 requestId/runId；相同域同 key 同摘要返回原状态与 runId，不同摘要 409，不同主体或目标 lane 的同名 key 独立。若未提供 key 则服务生成独立请求，不承诺重复 HTTP 提交合并。审计始终使用全局 requestId 关联，原客户端 key 只保存受控摘要且不作 run/acquisition 全局 ID。租约候选 60s，每 20s heartbeat，源轮询连接/单次请求 30s，整体获取 30min，接收批请求 30s，retry 最多 5 次、指数退避封顶 5min；阈值均配置化并由压测确认。超限停止自动重试并保留未决 lane，不能把失败当已回收。领取时记录 task handle 和 epoch；源若无法 resume/cancel/证明旧任务无副作用，拒绝把迟到快照用于本 run，保留对账记录。完成/取消/失败释放本地流、线程、文件预留及连接；远端未知状态不释放 pending。所有 run/claim/receipt/abort 的状态转换必须由 version/epoch/owner CAS 检验。

## 7.1 无快照、自动重试耗尽与人工恢复（M3）

FAILED/RETRY_WAIT 若尚无 committed snapshot，允许有 OPERATOR 权限的指定 lane 人工 retry：验证 frozen plan/source/配置版本、scope、上传包或外部只读读取引用仍合法有效，取得同 pending logical batch 的新 epoch 和 attempt，选择 source resume 或重新读取，进入 EXTRACTING；前态保持原 pinned baseline，读取仍须符合冻结 plan 的完整性和当前授权；source revision/token 如已冻结且失效，不得偷偷换新版本，返回 409 STALE_PLAN，要求先 abort 原批再按新计划受理。已收集但未 READY 的快照引用清理或隔离，旧 task handle 必须已终止或其迟到结果被 fencing gate 丢弃。源只读且未进入 receiver apply 不代表可以直接复用序号：人工 abort 走 §6.1 的 abortUnclaimed/abortClaimed 终态回执并消耗 sequence。若无法证明无副作用或获取回执，置 RECONCILE_REQUIRED；仅保留经授权的查询、恢复、对账操作，不可强制跳过或直接改数据库。

自动重试次数耗尽时保留 FAILED + RETRY_EXHAUSTED 控制原因及 pending batch，暴露 retry / abort 两条合法退出路径。人工 retry 每次由操作员显式批准，在相同 frozen plan 下增加一次 attempt、带单次超时；不能重置历史计数，继续设置有限自动重试预算。人工 abort 也幂等，一旦确认 FINISHED 返回 409 或当前成功结果（不得产生第二次 abort）；已确认 ABORTED 重复相同操作返回原回执。接收方不明确时 202 等待对账、不是 CANCELLED。恢复操作必须保存 actor、reason、原 requestId、attempt、决议及回执。

现有五表扩展（以下为逻辑 schema 合同，实际 DDL 随迁移提交及 H2/PG 测试落地）：

| 表 | 设计变更、关键约束 |
|---|---|
| extraction_run | 增 plan_ref、access_mode、scope_fingerprint、request_id、attempt、phase、lease_generation、pinned_previous_ref、delivery_receipt_id；request_id 是服务端全局 UUID 且 UNIQUE；仅引用受理请求记录，客户端幂等键不得用作此字段；状态/入队索引 |
| snapshot | 使用不可变业务引用、blob_fingerprint、scope_fingerprint、schema_version、input_semantics、manifest、publication_status、source_revision/cursor、retention 层；唯一作用域+内容引用；全量/增量可识别 |
| extraction_checkpoint | 保留现 lane=(source,scope,target)，单独 lane 状态表 unique laneId；checkpoint 历史唯一 (laneId,generation)，scopeFingerprint、configRevision、mappingVersion、accessMode 和 cursor 固化；lane pendingBatch/sequence/epoch/version CAS |
| external_change | event_id UNIQUE，ordinal（run内唯一）、change set ready 标记或独立 change_set 父记录、完整 source/target identity、old/new payload refs；有序分页索引 |
| acquisition_request | 服务端全局 request_id UNIQUE、outcome、明确 source/scope/batchRef/planRef；受理后失败可回查 run |
| 新增 delivery_batch/receipt | logicalBatchId/laneId/sequence/target/mappingVersion/ordinalRange/payload digest、eventId/batchId 稳定、提交/撤销回执、attempt/epoch/nextRetryAt/错误；唯一 lane+sequence、batchId+ordinalRange |
| 新增 source_definition/extraction_plan | 稳定源及能力配置版本、冻结计划、密钥引用；现有 LocalDrop/默认 schedule 配置兼容迁移 |
| 新增 request_idempotency | (principal_id, operation, lane_id, client_key_digest) UNIQUE；service_request_id UNIQUE，canonical_request_digest、run_id/response_ref、created_at；在受理事务同 acquisition/run 一起保存；服务端 UUID 全局唯一，客户端 key 可跨主体/operation/lane 重名 |

lane_state 与 delivery_receipt 约束：laneId 稳定主键；activeGeneration、lastConsumedDeliverySequence（每个 FINISHED/ABORTED 单调连续）、lastCommittedBaselineSequence（仅 FINISHED）、pendingLogicalBatchId、epoch、version 同行更新；pending 独占、同一 lane 只一个未决批次。receiver ledger 也同时持久化 lastConsumedDeliverySequence/lastCommittedBaselineSequence，以及 lane, sequence, batchId, acceptedEpoch, ordinalCount, manifest/planDigest, status, receiptId；接收 apply 变更及对应 receipt 在同一业务事务；FINISHED/ABORTED 终态及对应 sequence 游标在接收同事务提交。EDA 在确认不可变终态回执后，单事务提交 run、receipt、lane consumed+pending 释放；仅 FINISHED 推进 checkpoint 成功快照/水位。任何未知结果查询终态，不消费序号；确认重复回执按 digest 校验，冲突 RECONCILE_REQUIRED。

DB 约束应跨 H2（开发）与 PostgreSQL（生产）验证，迁移采用版本化脚本，保留兼容读写阶段、备份和回滚策略。在进程中断时从最后**已提交**阶段恢复。清理采取标记/核对引用/延迟物理回收/再删除 catalog；禁止删除活跃 run、成功基线和未完成交付引用；有意重建走单独 API。

# 8. API、操作、安全及部署

### 对外接口兼容方案

| 当前入口 | 目标行为 |
|---|---|
| POST /api/extractions | 异步 202、稳定 runId；身份验证、幂等键、明确 source/scope/模式；严格请求校验 |
| GET /api/extractions/{id} | run、实际 plan type、phase、attempt、统计、可恢复性及安全错误码 |
| GET /api/extractions | scope/source/status 过滤、分页及上限 |
| POST /api/extractions/{id}/replay | 已领取且失败/可恢复；有快照回放，无快照按 §7.1 原计划重取；异步受理，同 pending batch，冲突 409 |
| GET /api/extractions/{id}/changes | 稳定 ordinal 游标分页，保持版本兼容 |
| POST /api/acquisitions | 同一受理流程及审计；区分 queued/claimed/success |
| POST /api/drop | 单批精确绑定 requestId、验证 manifest；invalid 422、过大 413、冲突 409、压力 429/503 |
| GET /api/drop | 权限过滤的批次引用与状态；不暴露内部路径 |
| GET /api/snapshots | 可分页 catalog，状态、来源、计数；不可变 |
| DELETE /api/snapshots/{id} | 引用保护、拒绝活跃/基线对象；需权限，显式 reset/rebaseline 单独动作 |
| POST /api/extractions/{id}/abort | OPERATOR 且 lane allow-list；未领取可本地取消；已领取走 receiver 终态确认，202 pending，确定终态才 CANCELLED；部分交付未知 202 对账，禁止跳过；冲突 409 |
| POST /api/extractions/{id}/retry | OPERATOR 且 lane allow-list；retry exhausted/无快照可同 plan 重取；有效引用与 owner 检查；202，同请求键幂等；旧 plan、活动 owner、终态或错误配置→409 |

### 接口错误、最小权限与安全默认（M3/M4）

202 只表示持久受理；400 参数错误，401 未认证，403 已认证无操作权限，跨源/范围不可见资源返回统一 404；409 幂等 key 同值不同 body、正在处理或不允许 replay/重建、配置 generation 冲突；413 超限，422 manifest/coverage 或 contract 无效，429 单源/主体限流，503 服务/持久队列不可用。不泄漏 path、源凭据、原始记录和异常栈；统一 requestId/errorCode、审计原操作人与目标范围。

| 角色（默认拒绝） | 最小能力/边界 |
|---|---|
| OBSERVER | 仅授权 source/scope/target 的 run/status/统计；默认不读原始 payload |
| INGESTOR | 指定 source/scope 的受控上传/触发，禁止读取其他源、禁止配置变更 |
| OPERATOR | 已授权 lane 的查询、重试、取消；不能切换 mapping 或删除基线 |
| SOURCE_ADMIN | 配置指定 source/target/scope 的权限与密钥引用；不能自动授予自己其他源数据权限 |
| MAINTAINER | 受授权安全清理，无引用快照可删除；破坏性重建/改变 generation 必须单独明确批准并写审计 |
| RECEIVER_SERVICE | 仅对应目标 lane 的 begin/apply/finish/queryReceipt；服务身份、轮换、最小授权，无通用管理能力 |

生产默认不公开接入；强制认证、TLS、主体到 source/scope/target 的 allow-list，所有读写包括分页、changes、snapshot、drop、回执引用均检查；未知主体拒绝。source secret 仅配置引用，禁止在日志、URL、异常、快照或 repository 中存明文；敏感包暂存目录权限最小化、加密持久卷、日志默认脱敏，上传文件名不作业务 identity。原始 payload 读取须额外显式授权、限额和审计，不能通过路径或引用绕过权限。破坏性 API 不支持匿名/GET 副作用，显式重建和物理清理保留操作人与原因、受影响引用以及执行回执。开发 fixture 模式与生产隔离，生产禁用测试身份和日志 receiver。

### 部署建议（未启用）

本地维持 Java 17 / Spring Boot 3.3 / H2 开发和测试；生产采用 PostgreSQL 及持久化快照卷，服务暂时单实例，独立 worker 与有界队列，外部 adapter 按真实部署条件隔离。配置备份、版本迁移、健康/就绪检查、优雅停机及恢复演练，未经过故障测试不承诺高可用。指标：run 接收/等待/阶段耗时/失败率、快照资源及字节、diff 批次和变化量、checkpoint age、lease 过期、delivery backlog/重试、磁盘使用、队列深度、内存峰值；按 source/scope 可定位但避免高基数标签和敏感内容。SLA、规模、保留周期、队列/timeout 上限由真实负载定标，不能把初始默认当用户批准的生产指标。

# 9. 关键决策及还需证实的边界

| 决策 | 建议定稿 | 理由或待证实项 |
|---|---|---|
| 外部系统类型 | registry 稳定字符串而非写死枚举，AccessMode 保留枚举 | 新增来源不改核心 |
| 首期边界 | 获取、验证、快照、差分与可靠交付；内部 SDK 负责 ACL | 不跨 BC 直接写表 |
| 存储策略 | 首期快照优先；不强做可查询镜像库 | 真实回放需要不可变数据；旧 PASSTHROUGH 不是首期要求 |
| 交付方式 | 先验证现有接收接口与幂等回执；事件总线延后 | 以真实闭环为门槛 |
| 审计键 | 稳定外部身份，独立于内部 DB 主键 | 与源、范围、关系语义一致 |
| 增量能力 | 默认完整快照；外部增量能力实测后启用 | 防止缺失误删 |
| 首次与重建 | bootstrap 与 rebaseline 状态分开 | 解决现有 README/测试矛盾 |
| 规模 | 首期单实例，可靠恢复、有界内存；需要时多节点 | 不提前引入集群复杂度 |
| 待真实环境确认 | 内部接收 SDK 的类型、签名/版本、提交幂等契约；真实范围与权限、导出完成性、关系/删除语义、源版本/游标有效性；真实 SLO | 这些不是静态设计能证明，需测试环境、用户授权与官方接口文档 |

## 9.1 V5 首期真实垂直切片（H3）

后续讨论所述的首期链路：DOORS 9.6 已具备使用环境 → **DXL 全量只读导出**（Connector/Extractor 边界）→ 在同一合法测试 Module 获取 Requirement、动态 Attribute 与 Link 的完整性证据 → 不可变快照 A 和 B → 资源及关系变化 → AirEdge `InternalDataReceiver` / `DataObjectFramework` 对应内部模型（通过已授权接收 SDK，不跨库写业务表）→ 接收回执后的 Checkpoint。阶段二再对同一范围的 OSLC 结果与 DXL 的资源、属性类型、链接和删除语义进行并列验证，才能论证其增量能力。这里是 V5 意图恢复及验收边界，不声称仓库已经实现 DXL/OSLC，不凭空假定 SDK 签名、源接口行为或权限。

真实验收需：已授权且非敏感测试 Module、源版本和读权限、完整导出/稳定读取能力证据、明确可用的 DOORS 9.6 接入工具文档/环境、实际导出 fixture 与两次变化记录；AirEdge 接收接口/版本/测试环境/可检查的接收结果，及 §6.1 所需幂等+序列+fence 的事务契约。先确认实际代码及数据属于允许的一般工程数据集成；仅使用普通非敏感样本，不触及未经批准的源或项目。SDK 桩能验证 EDA 的本地协议、差分和恢复，但不能替代这条真实垂直链路的任何一项。现有 main 只含 LocalDrop；缺这些实测条件则 T01-R/T11-R/T13-R 未验收。

# 10. 可执行验收矩阵：设计完成 ≠ 实现完成

均为拟新增或强化的测试，现有仓库只读审阅，未实际执行 Maven。

| ID | 具体验收（输入→断言） | 建议测试位置 |
|---|---|---|
| T01 | 合法同源同范围 A={a,b}, B={a（内容已修改）,c}；首轮成功，再次运行产生 a UPDATE、b DELETE、c CREATE，重跑 B 零变化，checkpoint 指 B | ApiIntegrationTest；真实 PoC 单列 T01-R |
| T02 | 相同 batchId/同内容重投→相同逻辑引用；同 batch、不同内容→新引用，原内容 SHA 不变；不同 source/scope 相同 batch→各自正确归属；中途失败无 READY | LocalSnapshotStoreTest |
| T03 | 空/重复 identity、同 ID 不同类型冲突规则、跨范围关系、关系删除/新增、属性顺序变化不产生误变化；纯时间戳变化零 UPDATE | ContentHasherTest / SnapshotDiffDetectorTest |
| T04 | 部分导出、计数/哈希错误、范围改变、缺 part 或拿到 delta 时禁止完整快照删除；显式 delta 只删除 tombstone 指定对象 | SnapshotContractTest |
| T05 | 同 lane 并发提交+replay 仅一个 owner/pending；旧 epoch 迟到 apply/finish 被 receiver 拒绝，部分失败后新提交仅排队；不同 target lane 并行，重叠 scope 注册拒绝 | PostgreSQLConcurrencyIT |
| T06 | NEW 初次 CREATE；人为删除曾成功基线，状态 REBASELINE_REQUIRED，禁止自动 CREATE 洪泛；明确授权重建/恢复后才恢复 | ExtractionServiceTest / SnapshotMaintenanceIT |
| T07 | 上传同 scope A、B，分别绑定各自批次；解包中断、超限、越界、重复条目不触发获取、不覆盖既存包 | ApiIntegrationTest |
| T08 | 部分交付+回执超时+新 run；pending 阻塞；retry 同批同 sequence/eventId，接收无重复效应；取消未知不释放 lane；确定 abort/finish 才释放，finish 后成功水位事务推进 | DeliveryReplayIT |
| T09 | 分别在 claim、快照发布前后、差分写一半、接收成功未记回执、最终 commit 前终止服务；重启后恢复到可解释状态，无永久 RUNNING | RecoveryIT（真实 PostgreSQL） |
| T10 | 合成至少 100 万条作为候选压测规模，固定分片及批次；记录 wall clock、peak heap、GC、磁盘和接收速率；证明峰值内存不随总记录近线性增长、无 OOM；实际规模/阈值待定标 | StreamingPerformanceIT |
| T11 | 使用非敏感测试对象验证只读源→准确快照→变化→接收侧 SDK→一致的业务对象/关系，日志成功不是验收；确认不直接写内部表 | ReceiverContractIT + 测试环境 |
| T12 | 一批数据大于队列容量时可观测限流；源任务超时取消；快照引用尚用时拒绝删除；分页上限、认证/授权、禁用危险路径 | OperationsIT / ApiIntegrationTest |
| T13 | 模拟 capability 选择和增量语义；不同 accessMode 默认不能复用基线、mapping 变化需新 generation 对账、target 切换隔离；新增测试 connector 不修改核心 pipeline | ConnectorContractTest + 真实 PoC |
| T03b | 同端点多边稳定身份；属性 null/缺失/type/Decimal/有序数组差异；跨 Module 外部引用、UNKNOWN 完整性失败、建点先/删边先；对称断言只有逻辑变化发事件 | CanonicalContractIT |
| T04b | 伪造 complete=true 但 coverage 缺容器、权限/版本中途变化、读取结束标记缺失、旧 v1 无可信 receipt → 422/FAILED、零交付、checkpoint 不动；完整空集合需可信证据 | CompletionReceiptIT |
| T05b | 同 target 同 source 重叠范围拒绝；配置变更期间有 pending 拒绝启用 generation；mapping 新版本对账后才能 ACTIVE；新 target 不复用旧 checkpoint/不删旧对象 | LaneConfigIT |
| T08b | 旧 worker 在新 epoch claim 后迟到 apply/finish，接收业务事务拒绝；同 ordinal 不同 digest 409；部分旧批已成功恢复后不重复，后序 batch 严禁越过；abort 有确切无副作用或可信回执 | ReceiverFenceIT |
| T09b | READY_DIFF 重启复用原 eventId；接收事务成功但本地回执未知，重试得到相同回执；finish 事务崩溃前后验证 success/checkpoint/lane 原子；取消未确认保持 lane pending | RecoveryIT |
| T10b | 固定 512MiB Xmx、百万记录、fan-in 16/批500/文件64；heap 候选 ≤400MiB，十倍记录峰值增幅候选≤25%；模拟磁盘预算不足、超大单条、归并多趟及 payload 随机读取，确保失败不推进并回收孤儿 | StreamingPerformanceIT |
| T12b | 非授权主体跨 source/scope/target GET/LIST/cancel/replay/delete 拒绝，路径/错误/日志不泄密；相同幂等键不同请求 409；超时取消旧句柄、queued 限额、未决 run 持续阻塞 | AuthorizationIT / OperationsIT |
| T01-R | 在真实已授权非敏感 DOORS 9.6 测试 Module，经 DXL 两次完整只读获取；独立核对 Requirement、动态 Attribute、Link、删除和范围覆盖；验证 A→B 差分及第三次无变化 | 真实源验收，不可用 fixture 替代 |
| T11-R | 真实 AirEdge InternalDataReceiver / DataObjectFramework 测试环境接收、业务对象与关系对照、幂等/接收 fence/sequence/回执证实、失败重放且检查点成功后推进 | 真实 SDK 与业务模型验收 |
| T13-R | 同非敏感 Module 对照已验证 DXL 与候选 OSLC 完整/增量读取；核对属性类型、跨 Module links、删除、权限变化/游标分页，结果一致后才启用；无法证明则保留 DXL/full | 真实第二阶段对照验证 |
| T08c | 初始 consumed=6, successful baseline=6；领取 #7 后确定 abort（分别覆盖未 claim、已 claim 无副作用），receiver 持久 ABORTED 后断线，EDA 重启只查同回执；双方 consumed=7、baseline=6；重试 #7 abort 无新副作用、迟到 #7 apply/finish 被拒绝，再领取 #8 完成，双方 consumed/baseline=8，基线从原 #6 计算 | ReceiverSequenceIT / RecoveryIT |
| T09c | 原冻结 plan 获取失败且未有快照，自动 retry 耗尽；有权限 operator retry 仍用原 batch/sequence、epoch/attempt 增加，原 source ref 无效/配置变更 409；安全 abort 按 #7 ABORTED 消耗序号，不能证实效果时继续 pending；无权限 403/404 | PreSnapshotRecoveryIT |
| T12c | A、B 主体或不同 target lane 使用相同客户端 key、相同 operation，分别得到独立全局 requestId/runId；同域同 key 同摘要返回原 runId；同域同 key 不同摘要 409；并发同域同 key 只创建一个 acquisition/run | IdempotencyIT |

现有测试类已包含 diff、哈希、快照、service 和 API 基础路径；T01/T02 等有局部基础，其余需新测。实际验收必须保留命令、报告、版本及失败日志，不以设计承诺替代证据。

# 11. 演进路线与完成门

## P0：确定基线、建立测试夹具（本设计已完成梳理，工程未执行）

- 把本设计转为仓库 docs 及架构决策，确认实际本地工作树与远端 3a30089 的差异；保留在途改动。

- 冻结由真实场景定义的 scope、数据/关系语义、接收契约；准备非敏感测试夹具。建立 H2 与 PostgreSQL 测试命令，先跑现状测试保留失败基线。

## P1：只读获取与离线垂直切片

按 §9.1 以 DOORS 9.6 DXL 完整获取首个真实非敏感 Module（环境/权限可用时），形成两份完整快照；P1 实现精确批次绑定、可信完整性、identity、不可变快照、差分与**仅测试契约桩的接收**，验证 T01/T02/T03/T04/T07/T11 的 fixture 路径及可用时 T01-R。P1 不启用真实业务写入，不执行 T11-R；该门槛移至 P2 所有安全提交、权限、fence、序列与重放验收通过后。

## P2：正确性、重放及恢复

实现原子占有、pinned baseline、变化幂等、receiver fence/独立 consumed sequence 与 baseline、durable batch/receipt、成功 checkpoint 事务、可终止无快照失败及重启恢复；补 T05/T06/T08/T08c/T09/T09c/T12c，逐步迁移存量 schema、保留 API。其次通过完整权限/安全与接收契约桩回归，**只有 P2 的可靠性和安全门全部通过，真实接收侧协议能力经证实且有授权测试环境**，才允许真实业务测试写入，执行 T11-R 并核对实际回执/业务数据/关系/成功水位。若接收端无 fence/序列/幂等事务契约，禁止真实交付，其他通用实现仍可完成；T11-R 留未验收。每次小改动先有失败用例，再做修复，再回归。不得因重试丢已确认回执。

## P3：有界规模验证

将 reader/writer/diff/change repository/delivery 从全量 List 演进为有界 iterator + batch，保持持久化与输入顺序契约；测 T10 T12，记录实际指标与限制。发布候选需可快速回滚，升级前后数据可恢复。

## P4：按证据演进

第二阶段才在相同合法非敏感 Module 验证 OSLC，与已验证的 DXL 结果对照，只有满足 T13-R 时启用增量路径。根据真实积压、多消费者或离线查询需求决定事件总线、镜像和多实例，未达到触发条件不提前建设。

## 全部设计的完成门

- 设计通过门禁：每轮独立 reviewer 按 High（数据丢失/一致性、安全/核心目标阻断）、Medium（契约不明确、可测试性、资源或可恢复性缺口）、Low（不影响正确性的表达/维护建议）列 ID+依据+复现或验收建议；修订逐项引用修改与用例，复审核实关闭证据；未审、待确认或无证据不得标通过。仅在 High=0、Medium=0 时进入编码，Low 记录接受理由。

- 工程完成必须版本化代码与迁移评审通过、所有适用测试及真实端到端闭环通过、有负载/恢复/权限证据、操作与回滚文档。

- 仍需提供真实接收 SDK 契约、本地当前 EDA 工作副本/未提交内容以及合法测试环境。没有这些条件时不开展真实连接测试、不假填数据、不标所有任务完成。

**当前交接建议：** P1 只读/离线切片先行，P2 安全提交门通过后方接入真实 SDK 业务写入，P3 验证规模；避免再次宽泛重做架构。

# 12. Review 迭代与关闭记录

| 问题 | R2/R3 修订证据（定位） | 复审状态 |
|---|---|---|
| H1 下游迟到与越过 | R2 fencing/pending lane；R3 §6.1 consumedSequence 与 baseline 分离，未 claim abort 终态、回执丢失恢复，T08c；§11 真实写入移至安全门后 | R2 未关闭，R3 待独立复审 |
| H2 范围/配置/目标隔离 | §4 lane/generation、§4.1 禁止重叠、配置和映射对账、新 target 独立 bootstrap，T05b/T13 | R2 独立复审关闭 |
| H3 恢复真实 V5 路径 | §9.1 DXL 完整真实源→AirEdge 实际 SDK 接收，P1/P4，T01-R/T11-R/T13-R 与 fixture 区分 | R2 独立复审关闭 |
| M1 canonical 资源关系 | §4.2 明确类型、null/缺失、有序/集合、多边、不可见目标及依赖顺序，T03b | R2 独立复审关闭 |
| M2 完整性证明 | §5.1 completion/coverage/权限/一致性，v1 禁生产成功，T04b | R2 独立复审关闭 |
| M3 状态/retry/idempotency | R2 状态机；R3 §7 服务端全局 UUID 与主体/操作/lane 客户端幂等键隔离，§7.1 无快照失败人工 retry/abort，§8 API 与 T09c/T12c | R2 未关闭，R3 待独立复审 |
| M4 最小权限安全 | §8 RBAC + source/scope/target allow-list、敏感包配置、删除审计，T12b | R2 独立复审关闭 |
| M5 资源界限 | §6 fan-in、文件数、预算、旧 payload 有界索引、明确候选性能阈值、磁盘失败，T10b | R2 独立复审关闭 |
| L1 精确测试文案 | T01 修改后的 a，真实门槛单列 T01-R | R2 独立复审关闭 |

版本记录：R1 独立审查发现 High 3、Medium 5、Low 1；R2 复审确认关闭 H2/H3/M1/M2/M4/M5/L1，仍 High 1（H1）、Medium 1（M3）；R3 本次改动仅处理 H1/M3 所余闭环，等待独立复审。当前代码未改，设计门禁未通过。代码阶段单独保留 review/test 记录。

---

## 2026-12-30 独立复审后状态

R3 最终独立设计复审：High 0、Medium 0、Low 0；设计门禁通过，允许进入离线代码实现。上文是原始 R3 提审快照，历史的“待复审”“代码未改”不代表本次交付状态。实际代码、运行证据、生产验收缺口见 `VALIDATION-STATUS.md`。
